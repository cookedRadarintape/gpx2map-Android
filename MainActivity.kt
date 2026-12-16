package cooked.maalarintake.gpx2map

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.GeomagneticField
import android.net.Uri
import android.os.Bundle
import android.util.Xml
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.Canvas as GCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import kotlin.math.*

data class Pt(val lat: Double, val lon: Double)
data class Tr(val tx: Float = 0f, val ty: Float = 0f, val rot: Float = 0f, val s: Float = 1f)

val TRACK_COLORS = listOf(Color.Blue, Color.Red, Color.Magenta, Color(0xFF008000))

// accepts both "1.5" and "1,5"
fun num(s: String): Float? = s.replace(',', '.').toFloatOrNull()
fun fmt(v: Float): String = String.format(Locale.US, "%.2f", v)

fun parseGpx(input: InputStream): List<Pt> {
    val p = Xml.newPullParser()
    p.setInput(input, null)
    val rte = mutableListOf<Pt>()
    val trk = mutableListOf<Pt>()
    while (p.next() != XmlPullParser.END_DOCUMENT) {
        if (p.eventType != XmlPullParser.START_TAG) continue
        if (p.name != "rtept" && p.name != "trkpt") continue
        val lat = p.getAttributeValue(null, "lat")?.toDoubleOrNull() ?: continue
        val lon = p.getAttributeValue(null, "lon")?.toDoubleOrNull() ?: continue
        if (p.name == "rtept") rte += Pt(lat, lon) else trk += Pt(lat, lon)
    }
    return rte.ifEmpty { trk }
}

// meters east / south of the first point (y flipped for screen drawing)
fun projectToMeters(points: List<Pt>): List<Offset> {
    val phi0 = points[0].lat * PI / 180
    val lambda0 = points[0].lon * PI / 180
    val sl = sin(phi0)
    val r = 6356752.0 / (1 - 0.00669438 * sl * sl)
    return points.map {
        val y = (it.lat * PI / 180 - phi0) * r
        val x = (it.lon * PI / 180 - lambda0) * cos(phi0) * r
        Offset(x.toFloat(), (-y).toFloat())
    }
}

fun loadBitmap(ctx: Context, uri: Uri): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / sample > 4096) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return ctx.contentResolver.openInputStream(uri)
        ?.use { BitmapFactory.decodeStream(it, null, opts) }?.asImageBitmap()
}

// draws the map and the track, in map-image pixel coordinates
fun DrawScope.drawScene(
    bmp: ImageBitmap, track: List<Offset>, tr: Tr, corr: Float,
    color: Color, strokeW: Float, alpha: Float
) {
    drawImage(bmp)
    if (track.size < 2) return
    val path = Path()
    track.forEachIndexed { i, p -> if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y) }
    withTransform({
        translate(tr.tx, tr.ty)
        rotate(tr.rot + corr, Offset.Zero)
        scale(tr.s, tr.s, Offset.Zero)
    }) {
        drawPath(path, color.copy(alpha = alpha), style = Stroke(width = strokeW / tr.s))
    }
}

fun renderPng(
    bmp: ImageBitmap, track: List<Offset>, tr: Tr, corr: Float,
    color: Color, strokeW: Float, alpha: Float
): ByteArray {
    val out = ImageBitmap(bmp.width, bmp.height)
    CanvasDrawScope().draw(
        Density(1f), LayoutDirection.Ltr, GCanvas(out),
        Size(bmp.width.toFloat(), bmp.height.toFloat())
    ) { drawScene(bmp, track, tr, corr, color, strokeW, alpha) }
    val bytes = ByteArrayOutputStream()
    out.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, bytes)
    return bytes.toByteArray()
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { MaterialTheme { Screen() } }
    }
}

@Composable
fun Screen() {
    val ctx = LocalContext.current
    var points by remember { mutableStateOf<List<Pt>>(emptyList()) }
    var bitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var tr by remember { mutableStateOf(Tr()) }
    var widthMm by remember { mutableStateOf("100") }
    var scaleDen by remember { mutableStateOf("10000") }
    var strokeStr by remember { mutableStateOf("4") }
    var opacityStr by remember { mutableStateOf("100") }
    var colorIdx by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    // semi auto transform: 0 = off, 1 = tap start point, 2 = tap map point, 3 = tap track point
    var semi by remember { mutableStateOf(0) }
    var semiO by remember { mutableStateOf(Offset.Zero) }
    var semiM by remember { mutableStateOf(Offset.Zero) }
    // manual alignment boxes
    var xStr by remember { mutableStateOf("0") }
    var yStr by remember { mutableStateOf("0") }
    var rotStr by remember { mutableStateOf("0") }
    var sclStr by remember { mutableStateOf("1") }

    // keep the boxes in step with gestures / semi auto changes, without fighting the typing
    LaunchedEffect(tr) {
        if (abs((num(xStr) ?: Float.NaN) - tr.tx) > 0.005f) xStr = fmt(tr.tx)
        if (abs((num(yStr) ?: Float.NaN) - tr.ty) > 0.005f) yStr = fmt(tr.ty)
        if (abs((num(rotStr) ?: Float.NaN) - tr.rot) > 0.005f) rotStr = fmt(tr.rot)
        if (abs((num(sclStr) ?: Float.NaN) - tr.s) > 0.0005f) sclStr = String.format(Locale.US, "%.4f", tr.s)
    }

    val meters = remember(points) { if (points.size > 1) projectToMeters(points) else emptyList() }
    val corr = remember(points) {
        points.firstOrNull()?.let {
            -GeomagneticField(it.lat.toFloat(), it.lon.toFloat(), 0f, System.currentTimeMillis()).declination
        } ?: 0f
    }
    val mPerPx = bitmap?.let { b ->
        val w = num(widthMm)
        val d = num(scaleDen)
        if (w != null && d != null && w > 0 && d > 0) w / 1000f * d / b.width else null
    }
    val track = mPerPx?.let { k -> meters.map { it / k } } ?: emptyList()
    val color = TRACK_COLORS[colorIdx % TRACK_COLORS.size]
    val strokeW = (num(strokeStr) ?: 4f).coerceAtLeast(0.5f)
    val alpha = (num(opacityStr) ?: 100f).coerceIn(0f, 100f) / 100f

    val pickGpx = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) try {
            points = ctx.contentResolver.openInputStream(uri)!!.use { parseGpx(it) }
            error = null
        } catch (e: Exception) { error = e.message ?: "Could not read GPX" }
    }
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) try {
            loadBitmap(ctx, uri)?.let { b ->
                bitmap = b
                tr = Tr(b.width / 2f, b.height / 2f)
                strokeStr = max(3f, b.width / 300f).roundToInt().toString()
                semi = 0
            }
            error = null
        } catch (e: Exception) { error = e.message ?: "Could not read image" }
    }
    val saveMap = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val b = bitmap
        if (uri != null && b != null) {
            ctx.contentResolver.openOutputStream(uri)?.use {
                it.write(renderPng(b, track, tr, corr, color, strokeW, alpha))
            }
            val view = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "image/png")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try { ctx.startActivity(view) } catch (e: ActivityNotFoundException) {
                Toast.makeText(ctx, "Saved, but no app can open it", Toast.LENGTH_LONG).show()
            }
        }
    }

    val dec = KeyboardOptions(keyboardType = KeyboardType.Decimal)

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { pickImage.launch(arrayOf("image/*")) }) { Text("Map") }
            Button(onClick = { pickGpx.launch(arrayOf("*/*")) }) { Text("GPX") }
            Button(onClick = { colorIdx++ }) { Text("Color") }
            Button(
                onClick = { semi = if (semi == 0) 1 else 0 },
                enabled = track.isNotEmpty()
            ) { Text(if (semi == 0) "Align" else "Cancel") }
            Button(onClick = { saveMap.launch("map.png") }, enabled = bitmap != null) { Text("Save") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(widthMm, { widthMm = it }, Modifier.weight(1f), singleLine = true,
                label = { Text("Map width (mm)") }, keyboardOptions = dec)
            OutlinedTextField(scaleDen, { scaleDen = it }, Modifier.weight(1f), singleLine = true,
                label = { Text("Scale 1:") }, keyboardOptions = dec)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(strokeStr, { strokeStr = it }, Modifier.weight(1f), singleLine = true,
                label = { Text("Stroke width") }, keyboardOptions = dec)
            OutlinedTextField(opacityStr, { opacityStr = it }, Modifier.weight(1f), singleLine = true,
                label = { Text("Opacity (%)") }, keyboardOptions = dec)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(xStr, { xStr = it; num(it)?.let { v -> tr = tr.copy(tx = v) } },
                Modifier.weight(1f), singleLine = true, label = { Text("X") }, keyboardOptions = dec)
            OutlinedTextField(yStr, { yStr = it; num(it)?.let { v -> tr = tr.copy(ty = v) } },
                Modifier.weight(1f), singleLine = true, label = { Text("Y") }, keyboardOptions = dec)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(rotStr, { rotStr = it; num(it)?.let { v -> tr = tr.copy(rot = v) } },
                Modifier.weight(1f), singleLine = true, label = { Text("Rotation") }, keyboardOptions = dec)
            OutlinedTextField(sclStr, { sclStr = it; num(it)?.takeIf { v -> v > 0f }?.let { v -> tr = tr.copy(s = v) } },
                Modifier.weight(1f), singleLine = true, label = { Text("Scale") }, keyboardOptions = dec)
        }
        error?.let { Text(it, color = Color.Red) }
        when (semi) {
            1 -> Text("Tap the map where the track starts.")
            2 -> Text("Tap a point on the map.")
            3 -> Text("Tap the matching point on the track.")
        }

        val b = bitmap
        if (b == null) {
            Text("Open a map image and a GPX file, then drag, pinch and twist to line up the track.")
        } else {
            Canvas(
                Modifier.fillMaxWidth().weight(1f).clipToBounds().pointerInput(semi) {
                    if (semi == 0) {
                        detectTransformGestures { centroid, pan, zoom, angle ->
                            val img = bitmap
                            if (img != null) {
                                val f = min(size.width / img.width.toFloat(), size.height / img.height.toFloat())
                                val c = centroid / f
                                val a = Math.toRadians(angle.toDouble())
                                val cs = cos(a).toFloat()
                                val sn = sin(a).toFloat()
                                val dx = tr.tx - c.x
                                val dy = tr.ty - c.y
                                tr = Tr(
                                    c.x + pan.x / f + (dx * cs - dy * sn) * zoom,
                                    c.y + pan.y / f + (dx * sn + dy * cs) * zoom,
                                    tr.rot + angle, tr.s * zoom
                                )
                            }
                        }
                    } else {
                        detectTapGestures { pos ->
                            val img = bitmap ?: return@detectTapGestures
                            val f = min(size.width / img.width.toFloat(), size.height / img.height.toFloat())
                            val p = pos / f
                            when (semi) {
                                1 -> { tr = tr.copy(tx = p.x, ty = p.y); semiO = p; semi = 2 }
                                2 -> { semiM = p; semi = 3 }
                                3 -> {
                                    val tv = p - semiO
                                    val mv = semiM - semiO
                                    val tl = tv.getDistance()
                                    if (tl > 1f) {
                                        val diff = Math.toDegrees((atan2(mv.y, mv.x) - atan2(tv.y, tv.x)).toDouble()).toFloat()
                                        tr = tr.copy(rot = tr.rot + diff, s = tr.s * mv.getDistance() / tl)
                                    }
                                    semi = 0
                                }
                            }
                        }
                    }
                }
            ) {
                val f = min(size.width / b.width, size.height / b.height)
                withTransform({ scale(f, f, Offset.Zero) }) { drawScene(b, track, tr, corr, color, strokeW, alpha) }
                if (semi >= 2) drawCircle(Color.Black, 10f, semiO * f)
                if (semi >= 3) drawCircle(Color(0xFF008000), 10f, semiM * f)
            }
        }
    }
}
