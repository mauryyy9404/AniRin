package com.anizen.diagnostics

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.widget.Toast
import com.anizen.R
import com.anizen.data.profiles.Profiles
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Launcher entry that prepares diagnostics for sharing without booting the normal app. */
class ShareDiagnosticsActivity : Activity() {
    private val scope = MainScope()
    private var confirmation: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Profiles.hasLocalProfiles(this)) {
            Toast.makeText(this, R.string.diagnostics_open_profile, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        DiagnosticsLog.event("ShareDiagnosticsActivity.onCreate")
        // Exported for Android's launcher shortcut. Another app must not be able to create a
        // report in public Downloads simply by sending this activity an explicit intent.
        confirmation = AlertDialog.Builder(this)
            .setTitle(R.string.diagnostics_confirm_title)
            .setMessage(R.string.diagnostics_confirm_message)
            .setPositiveButton(R.string.diagnostics_confirm_create) { _, _ -> shareConfirmed() }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .create().also { dialog ->
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
                }
                dialog.show()
            }
    }

    private fun shareConfirmed() {
        if (Profiles.hasLocalProfiles(this)) {
            finish()
            return
        }
        scope.launch {
            val result = DiagnosticsShareManager.share(
                this@ShareDiagnosticsActivity,
                DiagnosticTrigger.SHORTCUT,
            )
            Toast.makeText(
                this@ShareDiagnosticsActivity,
                result.userMessage(),
                Toast.LENGTH_LONG,
            ).show()
            finish()
        }
    }

    override fun onDestroy() {
        confirmation?.dismiss()
        confirmation = null
        scope.cancel()
        super.onDestroy()
    }
}
