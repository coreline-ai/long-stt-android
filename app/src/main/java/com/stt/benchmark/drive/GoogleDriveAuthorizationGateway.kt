package com.stt.benchmark.drive

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import java.security.MessageDigest
import kotlinx.coroutines.tasks.await

/**
 * Google Identity Services를 Drive 업로드 경계로 제한한다.
 * access token과 선택된 account는 이 객체의 호출 범위를 벗어나 저장하지 않는다.
 */
class GoogleDriveAuthorizationGateway(
    private val context: Context,
) {
    sealed interface Outcome {
        data class Granted internal constructor(
            internal val token: String,
            internal val accountBindingId: String,
            internal val result: AuthorizationResult,
        ) : Outcome

        data class NeedsUserAction(val pendingIntent: PendingIntent) : Outcome
        data class Failure(val code: String) : Outcome
    }

    suspend fun authorize(): Outcome = try {
        val result = client().authorize(request()).await()
        if (result.hasResolution()) {
            result.pendingIntent?.let(Outcome::NeedsUserAction) ?: Outcome.Failure("AUTH_RESOLUTION_MISSING")
        } else {
            result.toGranted()
        }
    } catch (error: Throwable) {
        Outcome.Failure(DriveAuthorizationFailure.from(error))
    }

    fun consumeAuthorizationResult(intent: Intent?): Outcome {
        if (intent == null) return Outcome.Failure("AUTH_CANCELLED")
        return try {
            client().getAuthorizationResultFromIntent(intent).toGranted()
        } catch (error: Throwable) {
            Outcome.Failure(DriveAuthorizationFailure.from(error))
        }
    }

    suspend fun revoke(granted: Outcome.Granted): Boolean {
        val account = granted.result.toGoogleSignInAccount()?.account ?: return false
        return runCatching {
            client().revokeAccess(
                RevokeAccessRequest.builder()
                    .setAccount(account)
                    .setScopes(listOf(DRIVE_FILE_SCOPE))
                    .build(),
            ).await()
            true
        }.getOrDefault(false)
    }

    suspend fun clearToken(token: String) {
        if (token.isBlank()) return
        runCatching {
            client().clearToken(ClearTokenRequest.builder().setToken(token).build()).await()
        }
    }

    private fun client() = Identity.getAuthorizationClient(context.applicationContext)

    private fun request(): AuthorizationRequest = AuthorizationRequest.builder()
        .setRequestedScopes(listOf(DRIVE_FILE_SCOPE))
        .build()

    private fun AuthorizationResult.toGranted(): Outcome {
        if (hasResolution()) return pendingIntent?.let(Outcome::NeedsUserAction)
            ?: Outcome.Failure("AUTH_RESOLUTION_MISSING")
        if (!grantedScopes.contains(DRIVE_FILE_SCOPE.scopeUri)) return Outcome.Failure("DRIVE_SCOPE_DENIED")
        val token = accessToken.orEmpty()
        if (token.isBlank()) return Outcome.Failure("ACCESS_TOKEN_MISSING")
        val account = toGoogleSignInAccount()?.account ?: return Outcome.Failure("ACCOUNT_ID_MISSING")
        return Outcome.Granted(
            token,
            DriveAccountBinding.fromAccount(account.name.orEmpty(), account.type.orEmpty()),
            this,
        )
    }

    companion object {
        const val DRIVE_FILE_SCOPE_URI = "https://www.googleapis.com/auth/drive.file"
        val DRIVE_FILE_SCOPE = Scope(DRIVE_FILE_SCOPE_URI)
    }
}

/** Persists only a one-way, app-local account binding; account names never enter app storage. */
internal object DriveAccountBinding {
    fun fromAccount(accountName: String, accountType: String): String {
        require(accountName.isNotBlank() && accountType.isNotBlank()) { "Drive account identifier is missing" }
        return MessageDigest.getInstance("SHA-256")
            .digest(
                "long-stt-drive-account\u0000${accountType.lowercase()}\u0000${accountName.trim().lowercase()}"
                    .toByteArray(Charsets.UTF_8),
            )
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun matches(expected: String, actual: String): Boolean =
        expected.matches(DriveUploadSettings.ACCOUNT_BINDING_PATTERN) &&
            actual.matches(DriveUploadSettings.ACCOUNT_BINDING_PATTERN) &&
            MessageDigest.isEqual(expected.toByteArray(Charsets.US_ASCII), actual.toByteArray(Charsets.US_ASCII))
}

/**
 * Google Play services 세부 예외를 token·계정 정보 없이 앱이 복구 가능한 코드로 축소한다.
 * UI와 저장소에는 이 코드 또는 그에 대응하는 안내만 전달한다.
 */
internal object DriveAuthorizationFailure {
    const val DEVELOPER_CONFIGURATION = "AUTH_DEVELOPER_CONFIGURATION"
    const val USER_CANCELLED = "AUTH_CANCELLED"

    fun from(error: Throwable): String = (error as? ApiException)
        ?.let { fromStatusCode(it.statusCode) }
        ?: error.javaClass.simpleName.safeCode()

    fun fromStatusCode(statusCode: Int): String = when (statusCode) {
        CommonStatusCodes.DEVELOPER_ERROR -> DEVELOPER_CONFIGURATION
        CommonStatusCodes.CANCELED -> USER_CANCELLED
        else -> "AUTH_API_$statusCode"
    }

    fun userMessage(code: String): String = when (code) {
        DEVELOPER_CONFIGURATION ->
            "Google Drive 연결 설정이 이 앱과 일치하지 않습니다. " +
                "Google Cloud OAuth의 앱 패키지와 Debug 서명 SHA-1을 확인하세요. (GD-OAUTH-SETUP)"

        USER_CANCELLED -> "Google Drive 권한 승인을 취소했습니다. 필요하면 다시 연결하세요."
        "DRIVE_SCOPE_DENIED" -> "Google Drive 파일 권한이 승인되지 않았습니다. 권한을 허용한 뒤 다시 연결하세요."
        "ACCESS_TOKEN_MISSING" -> "Google Drive 접근 권한을 가져오지 못했습니다. 다시 연결하세요."
        "AUTH_RESOLUTION_MISSING" -> "Google Drive 권한 화면을 열지 못했습니다. Google Play 서비스를 확인하세요."
        else -> "Google Drive 권한을 확인하지 못했습니다. 다시 시도하세요."
    }

    private fun String.safeCode(): String = take(64).filter { it.isLetterOrDigit() || it == '_' }
}
