package com.velora.multiclone.backup

import android.app.Activity
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import androidx.credentials.CreateCredentialResponse
import androidx.credentials.CreatePasswordRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CredentialManagerCallback
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.GetPasswordOption
import androidx.credentials.PasswordCredential
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.GetCredentialException

/**
 * 0.2.44 (owner 31 Dec 22:44): optional «ذخیره در مدیر رمز گوگل» for the generated «کلید پشتیبان»
 * (Credential Manager: Google Password Manager or the user's own manager), and «پر کردن از مدیر رمز»
 * at restore. Optional only: the key is still shown and copied; anyone with access to that
 * password manager / Google account can see it (said in the dialog).
 */
object KeyVault {
    const val ID = "Hamzad backup key"

    fun save(activity: Activity, key: String, done: (Boolean, String?) -> Unit) {
        runCatching {
            CredentialManager.create(activity).createCredentialAsync(
                activity, CreatePasswordRequest(ID, key), CancellationSignal(), ContextCompat.getMainExecutor(activity),
                object : CredentialManagerCallback<CreateCredentialResponse, CreateCredentialException> {
                    override fun onResult(result: CreateCredentialResponse) = done(true, null)
                    override fun onError(e: CreateCredentialException) = done(false, e.type)
                },
            )
        }.onFailure { done(false, it.javaClass.simpleName) }
    }

    /** Asks the password manager for a saved key; [done] gets it, or null (none / cancelled). */
    fun fill(activity: Activity, done: (String?) -> Unit) {
        runCatching {
            val req = GetCredentialRequest.Builder().addCredentialOption(GetPasswordOption()).build()
            CredentialManager.create(activity).getCredentialAsync(
                activity, req, CancellationSignal(), ContextCompat.getMainExecutor(activity),
                object : CredentialManagerCallback<GetCredentialResponse, GetCredentialException> {
                    override fun onResult(result: GetCredentialResponse) {
                        val c = result.credential
                        done(if (c is PasswordCredential) c.password else null)
                    }
                    override fun onError(e: GetCredentialException) = done(null)
                },
            )
        }.onFailure { done(null) }
    }
}
