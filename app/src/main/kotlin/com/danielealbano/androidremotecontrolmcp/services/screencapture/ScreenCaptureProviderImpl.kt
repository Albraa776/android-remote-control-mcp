package com.danielealbano.androidremotecontrolmcp.services.screencapture

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.danielealbano.androidremotecontrolmcp.data.model.ScreenshotData
import com.danielealbano.androidremotecontrolmcp.mcp.McpToolException
import com.danielealbano.androidremotecontrolmcp.services.accessibility.AccessibilityServiceProvider
import com.danielealbano.androidremotecontrolmcp.services.accessibility.McpAccessibilityService
import com.danielealbano.androidremotecontrolmcp.services.shell.ElevatedShellSelector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject

/**
 * Production implementation of [ScreenCaptureProvider].
 *
 * On Android 11+ (API 30) it uses AccessibilityService.takeScreenshot() for capturing screenshots, which
 * requires no user consent or additional permissions beyond the accessibility service being enabled.
 *
 * On Android 9 (API 28) that API does not exist. The provider falls back to `screencap -p` executed through the
 * elevated shell (Shizuku running as the shell user, or root su), which is the same privilege level ADB has.
 * If no elevated backend is available the call fails with a clear permission error.
 *
 * This class is Hilt-injectable and stateless.
 */
class ScreenCaptureProviderImpl
    @Inject
    constructor(
        private val screenshotEncoder: ScreenshotEncoder,
        private val apiLevelProvider: ApiLevelProvider,
        private val accessibilityServiceProvider: AccessibilityServiceProvider,
        private val elevatedShellSelector: ElevatedShellSelector,
    ) : ScreenCaptureProvider {
        private sealed class ServiceValidation {
            data class Valid(
                val service: McpAccessibilityService,
            ) : ServiceValidation()

            data class Invalid(
                val error: McpToolException,
            ) : ServiceValidation()
        }

        @Suppress("ReturnCount")
        override suspend fun captureScreenshot(
            quality: Int,
            maxWidth: Int?,
            maxHeight: Int?,
        ): Result<ScreenshotData> {
            val bitmap =
                captureScreenshotBitmap(null, null).getOrElse { error -> return Result.failure(error) }
            var resizedBitmap: Bitmap? = null
            return try {
                resizedBitmap = screenshotEncoder.resizeBitmapProportional(bitmap, maxWidth, maxHeight)
                val screenshotData = screenshotEncoder.bitmapToScreenshotData(resizedBitmap, quality)
                Result.success(screenshotData)
            } finally {
                if (resizedBitmap != null && resizedBitmap !== bitmap) {
                    resizedBitmap.recycle()
                }
                bitmap.recycle()
            }
        }

        @SuppressLint("NewApi")
        @Suppress("ReturnCount", "TooGenericExceptionCaught")
        override suspend fun captureScreenshotBitmap(
            maxWidth: Int?,
            maxHeight: Int?,
        ): Result<Bitmap> {
            val validation = validateService()
            if (validation is ServiceValidation.Invalid) {
                return Result.failure(validation.error)
            }
            val service = (validation as ServiceValidation.Valid).service

            val bitmap =
                if (useAccessibilityCapture(service)) {
                    service.takeScreenshotBitmap()
                } else {
                    captureViaShell().getOrElse { error -> return Result.failure(error) }
                } ?: return Result.failure(
                    McpToolException.ActionFailed("Screenshot capture failed or timed out"),
                )

            return try {
                val resizedBitmap = screenshotEncoder.resizeBitmapProportional(bitmap, maxWidth, maxHeight)
                // If resize produced a new bitmap, recycle the original
                if (resizedBitmap !== bitmap) {
                    bitmap.recycle()
                }
                Result.success(resizedBitmap)
            } catch (e: Exception) {
                // Ensure original bitmap is recycled even if resize throws
                bitmap.recycle()
                Log.e(TAG, "Screenshot resize failed", e)
                Result.failure(
                    McpToolException.ActionFailed("Screenshot resize failed"),
                )
            }
        }

        private fun useAccessibilityCapture(service: McpAccessibilityService): Boolean =
            apiLevelProvider.getSdkInt() >= API_LEVEL_R && service.canTakeScreenshot()

        /**
         * Android 9 fallback: run `screencap -p` as the shell user through Shizuku (or root su) and decode the PNG.
         */
        @Suppress("TooGenericExceptionCaught")
        private suspend fun captureViaShell(): Result<Bitmap> {
            val backend =
                try {
                    elevatedShellSelector.select()
                } catch (e: Exception) {
                    return Result.failure(
                        McpToolException.PermissionDenied(
                            "Screenshot capture on Android 9 requires Shizuku to be running (or root). " +
                                "Details: ${e.message}",
                        ),
                    )
                }
            val processId = nextProcessId.getAndIncrement()
            return try {
                val spawned = backend.spawn(processId, "screencap -p")
                val bytes =
                    withContext(Dispatchers.IO) {
                        spawned.output.use { it.readBytes() }
                    }
                val exit = spawned.exit.await()
                if (exit.code != 0 || bytes.isEmpty()) {
                    Result.failure(
                        McpToolException.ActionFailed(
                            "Screenshot command failed (exit=${exit.code}, ${bytes.size} bytes): ${exit.reason ?: "screencap"}",
                        ),
                    )
                } else {
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bitmap == null) {
                        Result.failure(
                            McpToolException.ActionFailed("Could not decode the screenshot returned by screencap"),
                        )
                    } else {
                        Result.success(bitmap)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Shell screenshot failed", e)
                Result.failure(
                    McpToolException.ActionFailed("Screenshot capture failed: ${e.message ?: "unknown error"}"),
                )
            } finally {
                runCatching { backend.release(processId) }
            }
        }

        @Suppress("ReturnCount")
        private fun validateService(): ServiceValidation {
            val sdkInt = apiLevelProvider.getSdkInt()
            if (sdkInt < API_LEVEL_R && runCatching { elevatedShellSelector.select() }.isFailure) {
                return ServiceValidation.Invalid(
                    McpToolException.PermissionDenied(
                        "Screenshot capture on Android 9 requires Shizuku to be running (or root). " +
                            "Screenshots cannot be taken without it on this Android version.",
                    ),
                )
            }
            if (!accessibilityServiceProvider.isReady()) {
                return ServiceValidation.Invalid(
                    McpToolException.PermissionDenied(
                        "Accessibility service not enabled. Please enable it in Android Settings.",
                    ),
                )
            }
            val service =
                accessibilityServiceProvider.getContext() as? McpAccessibilityService
                    ?: return ServiceValidation.Invalid(
                        McpToolException.PermissionDenied(
                            "Accessibility service not enabled. Please enable it in Android Settings.",
                        ),
                    )
            if (sdkInt >= API_LEVEL_R && !service.canTakeScreenshot()) {
                return ServiceValidation.Invalid(
                    McpToolException.PermissionDenied(
                        "Screenshot capability not available on this device",
                    ),
                )
            }
            return ServiceValidation.Valid(service)
        }

        @Suppress("ReturnCount")
        override fun isScreenCaptureAvailable(): Boolean {
            if (!accessibilityServiceProvider.isReady()) return false
            val service = accessibilityServiceProvider.getContext() as? McpAccessibilityService ?: return false
            if (apiLevelProvider.getSdkInt() >= API_LEVEL_R && service.canTakeScreenshot()) return true
            // Android 9: available when an elevated shell backend (Shizuku or su) is ready.
            return runCatching { elevatedShellSelector.select() }.isSuccess
        }

        companion object {
            private const val TAG = "MCP:ScreenCapture"

            /** Android 11 (API 30) — minimum for AccessibilityService.takeScreenshot(). */
            private const val API_LEVEL_R = 30

            /** Process ids for the screenshot shell fallback, kept out of the ShellProcessManager id range. */
            private val nextProcessId = AtomicInteger(900_000)
        }
    }
