package app.doubao.wedged.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.doubao.wedged.core.TabNode
import java.net.URI
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Standard Material Symbols (24dp viewport) vector icons so Android chrome never uses raw
 * Raw text / punctuation characters are never used as icons anywhere in the Android UI.
 */
internal object WedgedIcons {
    private inline fun symbol(
        name: String,
        autoMirror: Boolean = false,
        fillType: PathFillType = PathFillType.NonZero,
        block: PathBuilder.() -> Unit,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
        autoMirror = autoMirror,
    ).path(
        fill = SolidColor(Color.Black),
        pathFillType = fillType,
        pathBuilder = block,
    ).build()

    private inline fun strokedSymbol(
        name: String,
        strokeWidth: Float = 2f,
        autoMirror: Boolean = false,
        block: PathBuilder.() -> Unit,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
        autoMirror = autoMirror,
    ).path(
        fill = null,
        stroke = SolidColor(Color.Black),
        strokeLineWidth = strokeWidth,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
        pathBuilder = block,
    ).build()

    val ArrowBack: ImageVector = symbol("ArrowBack", autoMirror = true) {
        moveTo(19f, 11f)
        horizontalLineTo(7.83f)
        lineToRelative(4.88f, -4.88f)
        curveToRelative(0.39f, -0.39f, 0.39f, -1.03f, 0f, -1.42f)
        curveToRelative(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0f)
        lineToRelative(-6.59f, 6.59f)
        curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
        lineToRelative(6.59f, 6.59f)
        curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
        curveToRelative(0.39f, -0.39f, 0.39f, -1.02f, 0f, -1.41f)
        lineTo(7.83f, 13f)
        horizontalLineTo(19f)
        curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
        reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
        close()
    }

    val ArrowForward: ImageVector = symbol("ArrowForward", autoMirror = true) {
        moveTo(5f, 13f)
        horizontalLineToRelative(11.17f)
        lineToRelative(-4.88f, 4.88f)
        curveToRelative(-0.39f, 0.39f, -0.39f, 1.03f, 0f, 1.42f)
        curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
        lineToRelative(6.59f, -6.59f)
        curveToRelative(0.39f, -0.39f, 0.39f, -1.02f, 0f, -1.41f)
        lineToRelative(-6.58f, -6.6f)
        curveToRelative(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0f)
        curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
        lineTo(16.17f, 11f)
        horizontalLineTo(5f)
        curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
        reflectiveCurveToRelative(0.45f, 1f, 1f, 1f)
        close()
    }

    val Refresh: ImageVector = symbol("Refresh") {
        moveTo(17.65f, 6.35f)
        curveTo(16.2f, 4.9f, 14.21f, 4f, 12f, 4f)
        curveToRelative(-4.42f, 0f, -7.99f, 3.58f, -7.99f, 8f)
        reflectiveCurveToRelative(3.57f, 8f, 7.99f, 8f)
        curveToRelative(3.73f, 0f, 6.84f, -2.55f, 7.73f, -6f)
        horizontalLineToRelative(-2.08f)
        curveToRelative(-0.82f, 2.33f, -3.04f, 4f, -5.65f, 4f)
        curveToRelative(-3.31f, 0f, -6f, -2.69f, -6f, -6f)
        reflectiveCurveToRelative(2.69f, -6f, 6f, -6f)
        curveToRelative(1.66f, 0f, 3.14f, 0.69f, 4.22f, 1.78f)
        lineTo(13f, 11f)
        horizontalLineToRelative(7f)
        verticalLineTo(4f)
        lineToRelative(-2.35f, 2.35f)
        close()
    }

    val Close: ImageVector = symbol("Close") {
        moveTo(18.3f, 5.71f)
        curveToRelative(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0f)
        lineTo(12f, 10.59f)
        lineTo(7.11f, 5.7f)
        curveToRelative(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0f)
        curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
        lineTo(10.59f, 12f)
        lineTo(5.7f, 16.89f)
        curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
        curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
        lineTo(12f, 13.41f)
        lineToRelative(4.89f, 4.89f)
        curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
        curveToRelative(0.39f, -0.39f, 0.39f, -1.02f, 0f, -1.41f)
        lineTo(13.41f, 12f)
        lineToRelative(4.89f, -4.89f)
        curveToRelative(0.38f, -0.38f, 0.38f, -1.02f, 0f, -1.4f)
        close()
    }

    val Add: ImageVector = symbol("Add") {
        moveTo(18f, 13f)
        horizontalLineToRelative(-5f)
        verticalLineToRelative(5f)
        curveToRelative(0f, 0.55f, -0.45f, 1f, -1f, 1f)
        reflectiveCurveToRelative(-1f, -0.45f, -1f, -1f)
        verticalLineToRelative(-5f)
        horizontalLineTo(6f)
        curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
        reflectiveCurveToRelative(0.45f, -1f, 1f, -1f)
        horizontalLineToRelative(5f)
        verticalLineTo(6f)
        curveToRelative(0f, -0.55f, 0.45f, -1f, 1f, -1f)
        reflectiveCurveToRelative(1f, 0.45f, 1f, 1f)
        verticalLineToRelative(5f)
        horizontalLineToRelative(5f)
        curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
        reflectiveCurveToRelative(-0.45f, 1f, -1f, 1f)
        close()
    }

    val MoreHoriz: ImageVector = symbol("MoreHoriz") {
        moveTo(6f, 10f)
        curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
        reflectiveCurveToRelative(0.9f, 2f, 2f, 2f)
        reflectiveCurveToRelative(2f, -0.9f, 2f, -2f)
        reflectiveCurveToRelative(-0.9f, -2f, -2f, -2f)
        close()
        moveTo(18f, 10f)
        curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
        reflectiveCurveToRelative(0.9f, 2f, 2f, 2f)
        reflectiveCurveToRelative(2f, -0.9f, 2f, -2f)
        reflectiveCurveToRelative(-0.9f, -2f, -2f, -2f)
        close()
        moveTo(12f, 10f)
        curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
        reflectiveCurveToRelative(0.9f, 2f, 2f, 2f)
        reflectiveCurveToRelative(2f, -0.9f, 2f, -2f)
        reflectiveCurveToRelative(-0.9f, -2f, -2f, -2f)
        close()
    }

    val Warning: ImageVector = symbol("Warning", fillType = PathFillType.EvenOdd) {
        moveTo(4.47f, 21f)
        horizontalLineToRelative(15.06f)
        curveToRelative(1.54f, 0f, 2.5f, -1.67f, 1.73f, -3f)
        lineTo(13.73f, 4.99f)
        curveToRelative(-0.77f, -1.33f, -2.69f, -1.33f, -3.46f, 0f)
        lineTo(2.74f, 18f)
        curveToRelative(-0.77f, 1.33f, 0.19f, 3f, 1.73f, 3f)
        close()
        moveTo(12f, 14f)
        curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
        verticalLineToRelative(-2f)
        curveToRelative(0f, -0.55f, 0.45f, -1f, 1f, -1f)
        reflectiveCurveToRelative(1f, 0.45f, 1f, 1f)
        verticalLineToRelative(2f)
        curveToRelative(0f, 0.55f, -0.45f, 1f, -1f, 1f)
        close()
        moveTo(13f, 18f)
        horizontalLineToRelative(-2f)
        verticalLineToRelative(-2f)
        horizontalLineToRelative(2f)
        verticalLineToRelative(2f)
        close()
    }

    val Language: ImageVector = strokedSymbol("Language", strokeWidth = 1.9f) {
        moveTo(12f, 3f)
        curveToRelative(4.97f, 0f, 9f, 4.03f, 9f, 9f)
        reflectiveCurveToRelative(-4.03f, 9f, -9f, 9f)
        reflectiveCurveToRelative(-9f, -4.03f, -9f, -9f)
        reflectiveCurveToRelative(4.03f, -9f, 9f, -9f)
        close()
        moveTo(3.6f, 9f)
        horizontalLineToRelative(16.8f)
        moveTo(3.6f, 15f)
        horizontalLineToRelative(16.8f)
        moveTo(12f, 3f)
        curveToRelative(2.5f, 2.5f, 3.8f, 5.6f, 3.8f, 9f)
        reflectiveCurveToRelative(-1.3f, 6.5f, -3.8f, 9f)
        curveToRelative(-2.5f, -2.5f, -3.8f, -5.6f, -3.8f, -9f)
        reflectiveCurveToRelative(1.3f, -6.5f, 3.8f, -9f)
        close()
    }

    val Search: ImageVector = symbol("Search") {
        moveTo(15.5f, 14f)
        horizontalLineToRelative(-0.79f)
        lineToRelative(-0.28f, -0.27f)
        curveToRelative(1.2f, -1.4f, 1.82f, -3.31f, 1.48f, -5.34f)
        curveToRelative(-0.47f, -2.78f, -2.79f, -5f, -5.59f, -5.34f)
        curveToRelative(-4.23f, -0.52f, -7.79f, 3.04f, -7.27f, 7.27f)
        curveToRelative(0.34f, 2.8f, 2.56f, 5.12f, 5.34f, 5.59f)
        curveToRelative(2.03f, 0.34f, 3.94f, -0.28f, 5.34f, -1.48f)
        lineToRelative(0.27f, 0.28f)
        verticalLineToRelative(0.79f)
        lineToRelative(4.25f, 4.25f)
        curveToRelative(0.41f, 0.41f, 1.08f, 0.41f, 1.49f, 0f)
        curveToRelative(0.41f, -0.41f, 0.41f, -1.08f, 0f, -1.49f)
        lineTo(15.5f, 14f)
        close()
        moveTo(9.5f, 14f)
        curveTo(7.01f, 14f, 5f, 11.99f, 5f, 9.5f)
        reflectiveCurveTo(7.01f, 5f, 9.5f, 5f)
        reflectiveCurveTo(14f, 7.01f, 14f, 9.5f)
        reflectiveCurveTo(11.99f, 14f, 9.5f, 14f)
        close()
    }

    val Share: ImageVector = symbol("Share") {
        moveTo(18f, 16.08f)
        curveToRelative(-0.76f, 0f, -1.44f, 0.3f, -1.96f, 0.77f)
        lineTo(8.91f, 12.7f)
        curveToRelative(0.05f, -0.23f, 0.09f, -0.46f, 0.09f, -0.7f)
        reflectiveCurveToRelative(-0.04f, -0.47f, -0.09f, -0.7f)
        lineToRelative(7.05f, -4.11f)
        curveToRelative(0.54f, 0.5f, 1.25f, 0.81f, 2.04f, 0.81f)
        curveToRelative(1.66f, 0f, 3f, -1.34f, 3f, -3f)
        reflectiveCurveToRelative(-1.34f, -3f, -3f, -3f)
        reflectiveCurveToRelative(-3f, 1.34f, -3f, 3f)
        curveToRelative(0f, 0.24f, 0.04f, 0.47f, 0.09f, 0.7f)
        lineTo(8.04f, 9.81f)
        curveTo(7.5f, 9.31f, 6.79f, 9f, 6f, 9f)
        curveToRelative(-1.66f, 0f, -3f, 1.34f, -3f, 3f)
        reflectiveCurveToRelative(1.34f, 3f, 3f, 3f)
        curveToRelative(0.79f, 0f, 1.5f, -0.31f, 2.04f, -0.81f)
        lineToRelative(7.12f, 4.16f)
        curveToRelative(-0.05f, 0.21f, -0.08f, 0.43f, -0.08f, 0.65f)
        curveToRelative(0f, 1.61f, 1.31f, 2.92f, 2.92f, 2.92f)
        reflectiveCurveToRelative(2.92f, -1.31f, 2.92f, -2.92f)
        reflectiveCurveToRelative(-1.31f, -2.92f, -2.92f, -2.92f)
        close()
    }

    val ContentCopy: ImageVector = symbol("ContentCopy") {
        moveTo(15f, 20f)
        horizontalLineTo(5f)
        verticalLineTo(7f)
        curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
        reflectiveCurveToRelative(-1f, 0.45f, -1f, 1f)
        verticalLineToRelative(13f)
        curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
        horizontalLineToRelative(10f)
        curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
        reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
        close()
        moveTo(20f, 16f)
        verticalLineTo(4f)
        curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
        horizontalLineTo(9f)
        curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
        verticalLineToRelative(12f)
        curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
        horizontalLineToRelative(9f)
        curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
        close()
        moveTo(18f, 16f)
        horizontalLineTo(9f)
        verticalLineTo(4f)
        horizontalLineToRelative(9f)
        verticalLineToRelative(12f)
        close()
    }

    val PushPin: ImageVector = symbol("PushPin") {
        moveTo(16f, 9f)
        verticalLineTo(4f)
        horizontalLineToRelative(1f)
        curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
        reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
        horizontalLineTo(7f)
        curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
        reflectiveCurveToRelative(0.45f, 1f, 1f, 1f)
        horizontalLineToRelative(1f)
        verticalLineToRelative(5f)
        curveToRelative(0f, 1.66f, -1.34f, 3f, -3f, 3f)
        verticalLineToRelative(2f)
        horizontalLineToRelative(5.97f)
        verticalLineToRelative(7f)
        lineToRelative(1f, 1f)
        lineToRelative(1f, -1f)
        verticalLineToRelative(-7f)
        horizontalLineTo(19f)
        verticalLineToRelative(-2f)
        curveToRelative(-1.66f, 0f, -3f, -1.34f, -3f, -3f)
        close()
    }

    val Shield: ImageVector = symbol("Shield") {
        moveTo(12f, 2f)
        lineTo(4f, 5f)
        verticalLineToRelative(6.09f)
        curveToRelative(0f, 5.05f, 3.41f, 9.76f, 8f, 10.91f)
        curveToRelative(4.59f, -1.15f, 8f, -5.86f, 8f, -10.91f)
        verticalLineTo(5f)
        lineToRelative(-8f, -3f)
        close()
        moveTo(18f, 11.09f)
        curveToRelative(0f, 4f, -2.55f, 7.7f, -6f, 8.83f)
        curveToRelative(-3.45f, -1.13f, -6f, -4.82f, -6f, -8.83f)
        verticalLineTo(6.31f)
        lineToRelative(6f, -2.12f)
        lineToRelative(6f, 2.12f)
        verticalLineToRelative(4.78f)
        close()
    }

    val Extension: ImageVector = symbol("Extension") {
        moveTo(20.5f, 11f)
        horizontalLineTo(19f)
        verticalLineTo(7f)
        curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
        horizontalLineToRelative(-4f)
        verticalLineTo(3.5f)
        curveTo(13f, 2.12f, 11.88f, 1f, 10.5f, 1f)
        reflectiveCurveTo(8f, 2.12f, 8f, 3.5f)
        verticalLineTo(5f)
        horizontalLineTo(4f)
        curveToRelative(-1.1f, 0f, -1.99f, 0.9f, -1.99f, 2f)
        verticalLineToRelative(3.8f)
        horizontalLineTo(3.5f)
        curveToRelative(1.49f, 0f, 2.7f, 1.21f, 2.7f, 2.7f)
        reflectiveCurveToRelative(-1.21f, 2.7f, -2.7f, 2.7f)
        horizontalLineTo(2f)
        verticalLineTo(20f)
        curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
        horizontalLineToRelative(3.8f)
        verticalLineToRelative(-1.5f)
        curveToRelative(0f, -1.49f, 1.21f, -2.7f, 2.7f, -2.7f)
        reflectiveCurveToRelative(2.7f, 1.21f, 2.7f, 2.7f)
        verticalLineTo(22f)
        horizontalLineTo(17f)
        curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
        verticalLineToRelative(-4f)
        horizontalLineToRelative(1.5f)
        curveToRelative(1.38f, 0f, 2.5f, -1.12f, 2.5f, -2.5f)
        reflectiveCurveTo(21.88f, 11f, 20.5f, 11f)
        close()
    }

    val InstallMobile: ImageVector = symbol("InstallMobile") {
        moveTo(17f, 18f)
        horizontalLineTo(7f)
        verticalLineTo(6f)
        horizontalLineToRelative(7f)
        verticalLineTo(1f)
        horizontalLineTo(7f)
        curveTo(5.9f, 1f, 5f, 1.9f, 5f, 3f)
        verticalLineToRelative(18f)
        curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
        horizontalLineToRelative(10f)
        curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
        verticalLineToRelative(-5f)
        horizontalLineToRelative(-2f)
        verticalLineToRelative(2f)
        close()
        moveTo(18f, 14f)
        lineToRelative(5f, -5f)
        lineToRelative(-1.41f, -1.41f)
        lineTo(19f, 10.17f)
        verticalLineTo(3f)
        horizontalLineToRelative(-2f)
        verticalLineToRelative(7.17f)
        lineToRelative(-2.59f, -2.58f)
        lineTo(13f, 9f)
        lineToRelative(5f, 5f)
        close()
    }

    val Code: ImageVector = strokedSymbol("Code", strokeWidth = 2.1f) {
        moveTo(9f, 18f)
        lineTo(3f, 12f)
        lineTo(9f, 6f)
        moveTo(15f, 6f)
        lineTo(21f, 12f)
        lineTo(15f, 18f)
    }

    val History: ImageVector = symbol("History") {
        moveTo(13f, 3f)
        curveToRelative(-4.97f, 0f, -9f, 4.03f, -9f, 9f)
        horizontalLineTo(1f)
        lineToRelative(3.89f, 3.89f)
        lineToRelative(0.07f, 0.14f)
        lineTo(9f, 12f)
        horizontalLineTo(6f)
        curveToRelative(0f, -3.87f, 3.13f, -7f, 7f, -7f)
        reflectiveCurveToRelative(7f, 3.13f, 7f, 7f)
        reflectiveCurveToRelative(-3.13f, 7f, -7f, 7f)
        curveToRelative(-1.93f, 0f, -3.68f, -0.79f, -4.94f, -2.06f)
        lineToRelative(-1.42f, 1.42f)
        curveTo(8.27f, 19.99f, 10.51f, 21f, 13f, 21f)
        curveToRelative(4.97f, 0f, 9f, -4.03f, 9f, -9f)
        reflectiveCurveToRelative(-4.03f, -9f, -9f, -9f)
        close()
        moveTo(12f, 8f)
        verticalLineToRelative(5f)
        lineToRelative(4.25f, 2.52f)
        lineToRelative(0.77f, -1.28f)
        lineToRelative(-3.52f, -2.09f)
        verticalLineTo(8f)
        horizontalLineTo(12f)
        close()
    }

    val Download: ImageVector = symbol("Download") {
        moveTo(19f, 9f)
        horizontalLineToRelative(-4f)
        verticalLineTo(3f)
        horizontalLineTo(9f)
        verticalLineToRelative(6f)
        horizontalLineTo(5f)
        lineToRelative(7f, 7f)
        lineToRelative(7f, -7f)
        close()
        moveTo(5f, 18f)
        verticalLineToRelative(2f)
        horizontalLineToRelative(14f)
        verticalLineToRelative(-2f)
        horizontalLineTo(5f)
        close()
    }

    val Folder: ImageVector = symbol("Folder") {
        moveTo(10f, 4f)
        horizontalLineTo(4f)
        curveToRelative(-1.1f, 0f, -1.99f, 0.9f, -1.99f, 2f)
        lineTo(2f, 18f)
        curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
        horizontalLineToRelative(16f)
        curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
        verticalLineTo(8f)
        curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
        horizontalLineToRelative(-8f)
        lineToRelative(-2f, -2f)
        close()
    }

    val ViewSidebar: ImageVector = symbol("ViewSidebar") {
        moveTo(19f, 4f)
        horizontalLineTo(5f)
        curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
        verticalLineToRelative(12f)
        curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
        horizontalLineToRelative(14f)
        curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
        verticalLineTo(6f)
        curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
        close()
        moveTo(9f, 18f)
        horizontalLineTo(5f)
        verticalLineTo(6f)
        horizontalLineToRelative(4f)
        verticalLineToRelative(12f)
        close()
        moveTo(19f, 18f)
        horizontalLineToRelative(-8f)
        verticalLineTo(6f)
        horizontalLineToRelative(8f)
        verticalLineToRelative(12f)
        close()
    }

    val Settings: ImageVector = symbol("Settings") {
        moveTo(19.14f, 12.94f)
        curveToRelative(0.04f, -0.3f, 0.06f, -0.61f, 0.06f, -0.94f)
        curveToRelative(0f, -0.32f, -0.02f, -0.64f, -0.07f, -0.94f)
        lineToRelative(2.03f, -1.58f)
        curveToRelative(0.18f, -0.14f, 0.23f, -0.41f, 0.12f, -0.61f)
        lineToRelative(-1.92f, -3.32f)
        curveToRelative(-0.12f, -0.22f, -0.37f, -0.29f, -0.59f, -0.22f)
        lineToRelative(-2.39f, 0.96f)
        curveToRelative(-0.5f, -0.38f, -1.03f, -0.7f, -1.62f, -0.94f)
        lineToRelative(-0.36f, -2.54f)
        curveToRelative(-0.04f, -0.24f, -0.24f, -0.41f, -0.48f, -0.41f)
        horizontalLineToRelative(-3.84f)
        curveToRelative(-0.24f, 0f, -0.43f, 0.17f, -0.47f, 0.41f)
        lineToRelative(-0.36f, 2.54f)
        curveToRelative(-0.59f, 0.24f, -1.13f, 0.57f, -1.62f, 0.94f)
        lineToRelative(-2.39f, -0.96f)
        curveToRelative(-0.22f, -0.08f, -0.47f, 0f, -0.59f, 0.22f)
        lineTo(2.74f, 8.87f)
        curveToRelative(-0.12f, 0.21f, -0.08f, 0.47f, 0.12f, 0.61f)
        lineToRelative(2.03f, 1.58f)
        curveToRelative(-0.05f, 0.3f, -0.09f, 0.63f, -0.09f, 0.94f)
        reflectiveCurveToRelative(0.02f, 0.64f, 0.07f, 0.94f)
        lineToRelative(-2.03f, 1.58f)
        curveToRelative(-0.18f, 0.14f, -0.23f, 0.41f, -0.12f, 0.61f)
        lineToRelative(1.92f, 3.32f)
        curveToRelative(0.12f, 0.22f, 0.37f, 0.29f, 0.59f, 0.22f)
        lineToRelative(2.39f, -0.96f)
        curveToRelative(0.5f, 0.38f, 1.03f, 0.7f, 1.62f, 0.94f)
        lineToRelative(0.36f, 2.54f)
        curveToRelative(0.05f, 0.24f, 0.24f, 0.41f, 0.48f, 0.41f)
        horizontalLineToRelative(3.84f)
        curveToRelative(0.24f, 0f, 0.44f, -0.17f, 0.47f, -0.41f)
        lineToRelative(0.36f, -2.54f)
        curveToRelative(0.59f, -0.24f, 1.13f, -0.56f, 1.62f, -0.94f)
        lineToRelative(2.39f, 0.96f)
        curveToRelative(0.22f, 0.08f, 0.47f, 0f, 0.59f, -0.22f)
        lineToRelative(1.92f, -3.32f)
        curveToRelative(0.12f, -0.22f, 0.07f, -0.47f, -0.12f, -0.61f)
        lineToRelative(-2.01f, -1.58f)
        close()
        moveTo(12f, 15.6f)
        curveToRelative(-1.98f, 0f, -3.6f, -1.62f, -3.6f, -3.6f)
        reflectiveCurveToRelative(1.62f, -3.6f, 3.6f, -3.6f)
        reflectiveCurveToRelative(3.6f, 1.62f, 3.6f, 3.6f)
        reflectiveCurveToRelative(-1.62f, 3.6f, -3.6f, 3.6f)
        close()
    }

    val ChevronRight: ImageVector = strokedSymbol("ChevronRight", strokeWidth = 2.1f, autoMirror = true) {
        moveTo(9f, 6f)
        lineTo(15f, 12f)
        lineTo(9f, 18f)
    }

    val ChevronUp: ImageVector = strokedSymbol("ChevronUp", strokeWidth = 2.1f) {
        moveTo(6f, 15f)
        lineTo(12f, 9f)
        lineTo(18f, 15f)
    }

    val ChevronDown: ImageVector = strokedSymbol("ChevronDown", strokeWidth = 2.1f) {
        moveTo(6f, 9f)
        lineTo(12f, 15f)
        lineTo(18f, 9f)
    }

    val Check: ImageVector = strokedSymbol("Check", strokeWidth = 2.2f) {
        moveTo(5f, 12.5f)
        lineTo(10f, 17.5f)
        lineTo(19f, 7.5f)
    }

    val VisibilityOff: ImageVector = strokedSymbol("VisibilityOff", strokeWidth = 1.9f) {
        moveTo(3f, 3f)
        lineTo(21f, 21f)
        moveTo(10.58f, 10.58f)
        curveToRelative(-0.78f, 0.78f, -0.78f, 2.05f, 0f, 2.83f)
        curveToRelative(0.78f, 0.78f, 2.05f, 0.78f, 2.83f, 0f)
        moveTo(6.71f, 6.71f)
        curveTo(4.65f, 8.04f, 3.11f, 9.9f, 2f, 12f)
        curveToRelative(1.73f, 3.61f, 5.5f, 6.5f, 10f, 6.5f)
        curveToRelative(1.87f, 0f, 3.63f, -0.5f, 5.14f, -1.36f)
        moveTo(9.88f, 5.66f)
        curveTo(10.56f, 5.55f, 11.27f, 5.5f, 12f, 5.5f)
        curveToRelative(4.5f, 0f, 8.27f, 2.89f, 10f, 6.5f)
        curveToRelative(-0.63f, 1.32f, -1.5f, 2.53f, -2.56f, 3.55f)
    }
}

internal fun isInsecureWebUrl(url: String?, isLocalDocument: Boolean = false): Boolean {
    if (isLocalDocument || url.isNullOrBlank()) return false
    val trimmed = url.trim()
    if (!trimmed.startsWith("http://", ignoreCase = true)) return false
    val parsed = trimmed.toHttpUrlOrNull() ?: return true
    return !parsed.isHttps
}

internal fun parseAccentColor(hex: String?, fallback: Color): Color {
    if (hex.isNullOrBlank()) return fallback
    val clean = hex.trim().removePrefix("#")
    val value = clean.toLongOrNull(16) ?: return fallback
    return when (clean.length) {
        6 -> Color((0xFF000000L or value).toInt())
        8 -> Color(value.toInt())
        else -> fallback
    }
}

internal fun cleanSpaceGlyph(glyph: String?): String? {
    if (glyph.isNullOrBlank()) return null
    val trimmed = glyph.trim()
    if (trimmed in setOf("●", "•", "○", "◦", "*", "·")) return null
    if (trimmed.any { it in '\uE000'..'\uF8FF' }) return null
    return trimmed
}

internal fun isInternalLocalVirtualHost(host: String): Boolean =
    host.equals("local.androidplatform.net", ignoreCase = true) ||
        host.endsWith(".local.androidplatform.net", ignoreCase = true)

private fun fileNameFromUri(value: String): String {
    val path = runCatching { URI(value).path }.getOrNull() ?: value.substringBefore('?').substringBefore('#')
    return path.substringAfterLast('/')
}

internal fun formatDisplayAddress(url: String?, localLabel: String?): String {
    if (!localLabel.isNullOrBlank()) {
        return if (localLabel.startsWith("file:", ignoreCase = true)) {
            fileNameFromUri(localLabel).ifBlank { localLabel }
        } else localLabel
    }
    val raw = url?.trim().orEmpty()
    if (raw.isBlank() || raw == "about:blank") return ""
    raw.toHttpUrlOrNull()?.let { parsed ->
        if (isInternalLocalVirtualHost(parsed.host)) {
            if (parsed.host.startsWith("single-", ignoreCase = true)) return "本地文件"
            return parsed.pathSegments.lastOrNull { it.isNotBlank() } ?: "本地文件"
        }
        val host = parsed.host.removePrefix("www.")
        val name = if (':' in host) "[$host]" else host
        val defaultPort = if (parsed.isHttps) 443 else 80
        return if (parsed.port == defaultPort) name else "$name:${parsed.port}"
    }
    if (raw.startsWith("file:", ignoreCase = true)) return fileNameFromUri(raw)
    return raw.substringBefore(':').substringBefore('/').substringBefore('?').substringBefore('#')
}

internal fun TabNode.displayTitle(shortAddress: String): String =
    title.trim().takeUnless {
        it.isEmpty() || it == "about:blank" || it == url ||
            it == url.removePrefix("https://").removePrefix("http://") ||
            it.contains(".local.androidplatform.net", ignoreCase = true) ||
            it.equals("local.androidplatform.net", ignoreCase = true)
    } ?: shortAddress.ifBlank { "新标签页" }

private val BADGE_PALETTE = listOf(
    Color(0xFF3F67C6),
    Color(0xFF2B8A57),
    Color(0xFFC06C2B),
    Color(0xFF8355C4),
    Color(0xFFC44577),
    Color(0xFF1F879B),
    Color(0xFF7B6B2B),
)

/**
 * Renders the site badge inside tab rows, pinned tiles, and the address bar.
 * Insecure HTTP sites always replace the site icon with a warning mark (Doc 07 §2.2).
 */
@Composable
internal fun SiteBadge(
    title: String,
    url: String,
    insecure: Boolean,
    isNewTab: Boolean = false,
    size: Dp = 20.dp,
    modifier: Modifier = Modifier,
) {
    if (insecure) {
        Icon(
            imageVector = WedgedIcons.Warning,
            contentDescription = "Not secure",
            tint = MaterialTheme.colorScheme.error,
            modifier = modifier.size(size),
        )
        return
    }
    if (isNewTab || (url.isBlank() || url == "about:blank") && title.isBlank()) {
        Icon(
            imageVector = WedgedIcons.Language,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier.size(size - 2.dp),
        )
        return
    }
    val host = url.toHttpUrlOrNull()?.host?.takeUnless(::isInternalLocalVirtualHost)?.removePrefix("www.").orEmpty()
    val seedSource = host.ifBlank { title }
    val initial = seedSource.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString()
    if (initial == null) {
        Icon(
            imageVector = WedgedIcons.Language,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier.size(size - 2.dp),
        )
        return
    }
    val color = BADGE_PALETTE[(seedSource.hashCode() and 0x7FFFFFFF) % BADGE_PALETTE.size]
    val fg = if (color.luminance() > 0.48f) Color(0xFF14161A) else Color.White
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(6.dp))
            .background(color),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial,
            color = fg,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}
