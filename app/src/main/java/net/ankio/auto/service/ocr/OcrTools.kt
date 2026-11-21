package net.ankio.auto.service.ocr

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.provider.Settings
import android.view.Display
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import com.google.android.accessibility.selecttospeak.SelectToSpeakService.OcrWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.ankio.auto.storage.Logger
import net.ankio.auto.utils.SystemUtils
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume

/**
 * OCR 助手：负责截图与前台应用检测
 */
object OcrTools {

    private val SERVICE_CLASS = SelectToSpeakService::class.java
    // ======================== 核心功能 ========================

    internal suspend fun awaitOcrWindow(readText: Boolean, readStructure: Boolean): OcrWindow? {
        return withTimeoutOrNull(3_000L) {
            var connectedService: SelectToSpeakService? = null
            var window: OcrWindow? = null
            while (window == null) {
                val service = SelectToSpeakService.instance
                if (service != null) {
                    if (service !== connectedService) {
                        connectedService = service
                        val shadeDismissed = service.performGlobalAction(
                            AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
                        )
                        if (shadeDismissed) delay(500)
                    }
                    val candidate = withContext(Dispatchers.Default) {
                        service.collectOcrWindow(readText, readStructure)
                    }
                    if (SelectToSpeakService.instance === service) {
                        window = candidate
                    }
                }
                if (window == null) delay(100)
            }
            window
        }
    }

    /** 截取屏幕，并在截图请求前后核对前台窗口。 */
    internal suspend fun takeScreenshot(target: OcrWindow, outFile: File): Boolean {
        val service = SelectToSpeakService.instance ?: return false

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        if (!service.isOcrWindowCurrent(target)) {
            Logger.d("[OcrTopApp] Foreground window changed before screenshot: ${target.id}")
            return false
        }

        return suspendCancellableCoroutine { cont ->
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        val success = try {
                            if (!cont.isActive || SelectToSpeakService.instance !== service ||
                                !service.isOcrWindowCurrent(target)
                            ) {
                                Logger.d("[OcrTopApp] Discarding screenshot for window ${target.id}")
                                false
                            } else {
                                Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)?.let { bitmap ->
                                    try {
                                        saveBitmap(bitmap, outFile)
                                    } finally {
                                        bitmap.recycle()
                                    }
                                } ?: false
                            }
                        } finally {
                            buffer.close()
                        }
                        cont.resume(success)
                    }

                    override fun onFailure(errorCode: Int) {
                        Logger.e("Screenshot failed: $errorCode")
                        cont.resume(false)
                    }
                })
        }
    }

    private fun saveBitmap(bitmap: Bitmap, file: File): Boolean = try {
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        true
    } catch (e: Exception) {
        false
    }

    // ======================== 权限管理 ========================

    fun hasPermission() = SystemUtils.isAccessibilityServiceEnabled(SERVICE_CLASS)


    /** 尝试开启无障碍：允许自动开启时先写 Secure Settings，否则直接跳系统设置页 */
    suspend fun requestPermission(allowAutoEnable: Boolean = true): Boolean {
        if (hasPermission()) return true

        if (allowAutoEnable && SystemUtils.canWriteSecureSettings()) {
            tryEnableViaSecureSettings()
            delay(800) // 等待服务启动
        }

        if (!hasPermission()) {
            withContext(Dispatchers.Main) { openSettings() }
            return false
        }
        return true
    }

    private suspend fun tryEnableViaSecureSettings() = withContext(Dispatchers.IO) {
        runCatching {
            SystemUtils.enableAccessibilityService(SERVICE_CLASS)
        }.onFailure {
            Logger.e("Enable accessibility via WRITE_SECURE_SETTINGS failed", it)
        }
    }

    private fun openSettings() {
        SystemUtils.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }
}
