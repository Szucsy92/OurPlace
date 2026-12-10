// ══════════════════════════════════════════════════════════════════════════════
// Qr.kt — QR-beolvasó
//
// Kamerakép (CameraX) + ZXing QR-felismerés, Google-szolgáltatások nélkül.
//
// Részei:
//   • QrScanner
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executors

/** QR-beolvasó (.qr-scanner): négyzetes, 1.5rem lekerekítés, középen világító keret. */
@Composable
fun QrScanner(onCode: (String) -> Unit, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current; val owner = LocalLifecycleOwner.current
    val exec = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) { onDispose { exec.shutdown() } }
    // ZXing (offline, Google Play-szolgáltatások nélkül): a kamera Y-síkjából (YUV_420_888) olvassuk a QR-t.
    val reader = remember { QRCodeReader() }
    val hints = remember { mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)) }
    val done = remember { booleanArrayOf(false) }
    val shape = RoundedCornerShape(24.dp)
    Box(modifier.fillMaxWidth().aspectRatio(1f).clip(shape).background(Color(0xFF0C1018)).border(1.dp, pal.glassEdge, shape)) {
        AndroidView(modifier = Modifier.fillMaxSize(), factory = { c ->
            val pv = PreviewView(c)
            val fut = ProcessCameraProvider.getInstance(c)
            fut.addListener({
                val provider = fut.get()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(pv.surfaceProvider) }
                val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                val mainExec = ContextCompat.getMainExecutor(c)
                analysis.setAnalyzer(exec) { proxy ->
                    try {
                        if (done[0]) return@setAnalyzer
                        val plane = proxy.planes[0]
                        val buf = plane.buffer
                        val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                        val src = PlanarYUVLuminanceSource(bytes, plane.rowStride, proxy.height, 0, 0, proxy.width, proxy.height, false)
                        val text = runCatching { reader.decode(BinaryBitmap(HybridBinarizer(src)), hints).text }.getOrNull()
                        if (text != null && !done[0]) { done[0] = true; mainExec.execute { onCode(text) } }
                    } finally { reader.reset(); proxy.close() }
                }
                provider.unbindAll()
                provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            }, ContextCompat.getMainExecutor(c))
            pv
        })
        // Sötétítés a keret körül (box-shadow: 0 0 0 999px shade 45%) + világító keret
        val scrim = pal.shade.copy(alpha = .45f)
        androidx.compose.foundation.Canvas(Modifier.fillMaxSize().graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }) {
            drawRect(scrim)
            val inset = size.width * 0.18f
            drawRoundRect(Color.Black, androidx.compose.ui.geometry.Offset(inset, inset), androidx.compose.ui.geometry.Size(size.width - 2 * inset, size.height - 2 * inset),
                androidx.compose.ui.geometry.CornerRadius(20.dp.toPx()), blendMode = androidx.compose.ui.graphics.BlendMode.Clear)
        }
        Box(Modifier.align(Alignment.Center).fillMaxSize(0.64f).border(2.dp, pal.primary, RoundedCornerShape(20.dp)))
    }
}
