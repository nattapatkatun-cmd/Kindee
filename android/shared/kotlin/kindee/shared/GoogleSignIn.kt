package kindee.shared

import android.annotation.SuppressLint
import android.app.Activity
import androidx.credentials.CredentialManager
import androidx.credentials.CredentialOption
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential

/** Asks the device for a Google account and returns its ID token for Firebase. */
suspend fun googleIdToken(activity: Activity): String {
    val clientId = webClientId(activity) ?: error("google-services.json ไม่มี web client ID")
    val token = try {
        request(activity, GetGoogleIdOption.Builder().setServerClientId(clientId).setFilterByAuthorizedAccounts(false).build())
    } catch (e: NoCredentialException) {
        request(activity, GetSignInWithGoogleOption.Builder(clientId).build())
    }
    return token
}

private suspend fun request(activity: Activity, option: CredentialOption): String {
    val result = CredentialManager.create(activity)
        .getCredential(activity, GetCredentialRequest.Builder().addCredentialOption(option).build())
    val credential = result.credential
    check(credential is CustomCredential && credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
        "ไม่ได้รับบัญชี Google"
    }
    return GoogleIdTokenCredential.createFrom(credential.data).idToken
}

// Generated from google-services.json, so it does not exist as R.string without that file.
@SuppressLint("DiscouragedApi")
private fun webClientId(activity: Activity): String? {
    val id = activity.resources.getIdentifier("default_web_client_id", "string", activity.packageName)
    return if (id == 0) null else activity.getString(id)
}
