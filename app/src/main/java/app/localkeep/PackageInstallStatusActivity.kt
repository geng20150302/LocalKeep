package app.localkeep

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Bundle
import android.widget.Toast

class PackageInstallStatusActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleStatus(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleStatus(intent)
    }

    private fun handleStatus(result: Intent) {
        val packageName = result.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
        when (result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirmation = result.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirmation != null) {
                    try {
                        startActivity(confirmation)
                    } catch (_: Exception) {
                        Toast.makeText(this, "无法打开系统确认界面，请返回本存重试。", Toast.LENGTH_LONG).show()
                    }
                } else {
                    Toast.makeText(this, "系统未返回安装确认界面。", Toast.LENGTH_LONG).show()
                }
                finish()
            }
            PackageInstaller.STATUS_SUCCESS -> {
                Toast.makeText(this, "应用安装成功：$packageName", Toast.LENGTH_LONG).show()
                finish()
            }
            else -> {
                val message = result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                Toast.makeText(this, "应用安装未完成：$packageName（$message）", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    companion object {
        const val ACTION_INSTALL_STATUS = "app.localkeep.action.INSTALL_STATUS"
        const val EXTRA_PACKAGE_NAME = "package_name"
    }
}
