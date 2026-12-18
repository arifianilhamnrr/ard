package com.ard.client

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Lightweight self-contained 24dp vector icons (replaces the ~30MB material-icons-extended AAR).
 */
object ArdIcons {
    private fun vec(name: String, block: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            path(
                fill = SolidColor(Color.White),
                pathFillType = PathFillType.NonZero,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                pathBuilder = block,
            )
        }.build()

    val Add: ImageVector by lazy {
        vec("Add") {
            moveTo(19f, 13f); horizontalLineTo(13f); verticalLineTo(19f); horizontalLineTo(11f)
            verticalLineTo(13f); horizontalLineTo(5f); verticalLineTo(11f); horizontalLineTo(11f)
            verticalLineTo(5f); horizontalLineTo(13f); verticalLineTo(11f); horizontalLineTo(19f); close()
        }
    }

    val PlayArrow: ImageVector by lazy {
        vec("PlayArrow") {
            moveTo(8f, 5f); verticalLineTo(19f); lineTo(19f, 12f); close()
        }
    }

    val Monitor: ImageVector by lazy {
        vec("Monitor") {
            moveTo(20f, 3f); horizontalLineTo(4f)
            curveTo(2.9f, 3f, 2f, 3.9f, 2f, 5f); verticalLineTo(16f)
            curveTo(2f, 17.1f, 2.9f, 18f, 4f, 18f); horizontalLineTo(9f)
            verticalLineTo(20f); horizontalLineTo(7f); verticalLineTo(22f); horizontalLineTo(17f)
            verticalLineTo(20f); horizontalLineTo(15f); verticalLineTo(18f); horizontalLineTo(20f)
            curveTo(21.1f, 18f, 22f, 17.1f, 22f, 16f); verticalLineTo(5f)
            curveTo(22f, 3.9f, 21.1f, 3f, 20f, 3f); close()
            moveTo(20f, 16f); horizontalLineTo(4f); verticalLineTo(5f); horizontalLineTo(20f); close()
        }
    }

    val WifiFind: ImageVector by lazy {
        vec("WifiFind") {
            moveTo(12f, 4f); curveTo(7.3f, 4f, 3.1f, 5.9f, 0f, 9f); lineTo(12f, 21f); lineTo(24f, 9f)
            curveTo(20.9f, 5.9f, 16.7f, 4f, 12f, 4f); close()
            moveTo(12f, 18.2f); lineTo(2.9f, 9.1f)
            curveTo(5.5f, 7.1f, 8.6f, 6f, 12f, 6f); curveTo(15.4f, 6f, 18.5f, 7.1f, 21.1f, 9.1f); close()
        }
    }

    val WifiOff: ImageVector by lazy {
        vec("WifiOff") {
            moveTo(2.1f, 3.5f); lineTo(3.5f, 2.1f); lineTo(21.9f, 20.5f); lineTo(20.5f, 21.9f)
            lineTo(15.5f, 16.9f); lineTo(12f, 20.5f); lineTo(1f, 9.5f)
            curveTo(2.5f, 8.1f, 4.2f, 6.9f, 6.1f, 6.1f); lineTo(2.1f, 3.5f); close()
            moveTo(12f, 4f); curveTo(16.6f, 4f, 20.8f, 5.9f, 23.8f, 8.9f)
            lineTo(18.5f, 14.2f); lineTo(8.9f, 4.6f); curveTo(9.9f, 4.2f, 10.9f, 4f, 12f, 4f); close()
        }
    }

    val PhonelinkLock: ImageVector by lazy {
        vec("PhonelinkLock") {
            moveTo(18f, 8f); horizontalLineTo(17f); verticalLineTo(6f)
            curveTo(17f, 3.24f, 14.76f, 1f, 12f, 1f); curveTo(9.24f, 1f, 7f, 3.24f, 7f, 6f)
            verticalLineTo(8f); horizontalLineTo(6f); curveTo(4.9f, 8f, 4f, 8.9f, 4f, 10f)
            verticalLineTo(20f); curveTo(4f, 21.1f, 4.9f, 22f, 6f, 22f); horizontalLineTo(18f)
            curveTo(19.1f, 22f, 20f, 21.1f, 20f, 20f); verticalLineTo(10f)
            curveTo(20f, 8.9f, 19.1f, 8f, 18f, 8f); close()
            moveTo(12f, 17f); curveTo(10.9f, 17f, 10f, 16.1f, 10f, 15f)
            curveTo(10f, 13.9f, 10.9f, 13f, 12f, 13f); curveTo(13.1f, 13f, 14f, 13.9f, 14f, 15f)
            curveTo(14f, 16.1f, 13.1f, 17f, 12f, 17f); close()
            moveTo(15.1f, 8f); horizontalLineTo(8.9f); verticalLineTo(6f)
            curveTo(8.9f, 4.29f, 10.29f, 2.9f, 12f, 2.9f)
            curveTo(13.71f, 2.9f, 15.1f, 4.29f, 15.1f, 6f); close()
        }
    }

    val LinkOff: ImageVector by lazy {
        vec("LinkOff") {
            moveTo(17f, 7f); horizontalLineTo(13f); verticalLineTo(8.9f); horizontalLineTo(17f)
            curveTo(18.71f, 8.9f, 20.1f, 10.29f, 20.1f, 12f)
            curveTo(20.1f, 13.43f, 19.12f, 14.63f, 17.79f, 14.99f); lineTo(19.25f, 16.45f)
            curveTo(20.92f, 15.56f, 22f, 13.9f, 22f, 12f); curveTo(22f, 9.24f, 19.76f, 7f, 17f, 7f); close()
            moveTo(2f, 4.27f); lineTo(5.11f, 7.38f); curveTo(3.29f, 8.12f, 2f, 9.91f, 2f, 12f)
            curveTo(2f, 14.76f, 4.24f, 17f, 7f, 17f); horizontalLineTo(11f); verticalLineTo(15.1f)
            horizontalLineTo(7f); curveTo(5.29f, 15.1f, 3.9f, 13.71f, 3.9f, 12f)
            curveTo(3.9f, 10.59f, 4.86f, 9.41f, 6.17f, 9.03f); lineTo(8.14f, 11f); horizontalLineTo(8f)
            verticalLineTo(13f); horizontalLineTo(10.14f); lineTo(19.73f, 22.59f); lineTo(21f, 21.32f)
            lineTo(3.27f, 3f); close()
        }
    }

    val MoreHoriz: ImageVector by lazy {
        vec("MoreHoriz") {
            moveTo(6f, 10f); curveTo(4.9f, 10f, 4f, 10.9f, 4f, 12f); curveTo(4f, 13.1f, 4.9f, 14f, 6f, 14f)
            curveTo(7.1f, 14f, 8f, 13.1f, 8f, 12f); curveTo(8f, 10.9f, 7.1f, 10f, 6f, 10f); close()
            moveTo(18f, 10f); curveTo(16.9f, 10f, 16f, 10.9f, 16f, 12f); curveTo(16f, 13.1f, 16.9f, 14f, 18f, 14f)
            curveTo(19.1f, 14f, 20f, 13.1f, 20f, 12f); curveTo(20f, 10.9f, 19.1f, 10f, 18f, 10f); close()
            moveTo(12f, 10f); curveTo(10.9f, 10f, 10f, 10.9f, 10f, 12f); curveTo(10f, 13.1f, 10.9f, 14f, 12f, 14f)
            curveTo(13.1f, 14f, 14f, 13.1f, 14f, 12f); curveTo(14f, 10.9f, 13.1f, 10f, 12f, 10f); close()
        }
    }

    val Edit: ImageVector by lazy {
        vec("Edit") {
            moveTo(3f, 17.25f); verticalLineTo(21f); horizontalLineTo(6.75f)
            lineTo(17.81f, 9.94f); lineTo(14.06f, 6.19f); close()
            moveTo(20.71f, 7.04f); curveTo(21.1f, 6.65f, 21.1f, 6.02f, 20.71f, 5.63f)
            lineTo(18.37f, 3.29f); curveTo(17.98f, 2.9f, 17.35f, 2.9f, 16.96f, 3.29f)
            lineTo(15.13f, 5.12f); lineTo(18.88f, 8.87f); close()
        }
    }

    val ContentCopy: ImageVector by lazy {
        vec("ContentCopy") {
            moveTo(16f, 1f); horizontalLineTo(4f); curveTo(2.9f, 1f, 2f, 1.9f, 2f, 3f)
            verticalLineTo(17f); horizontalLineTo(4f); verticalLineTo(3f); horizontalLineTo(16f); close()
            moveTo(19f, 5f); horizontalLineTo(8f); curveTo(6.9f, 5f, 6f, 5.9f, 6f, 7f)
            verticalLineTo(21f); curveTo(6f, 22.1f, 6.9f, 23f, 8f, 23f); horizontalLineTo(19f)
            curveTo(20.1f, 23f, 21f, 22.1f, 21f, 21f); verticalLineTo(7f)
            curveTo(21f, 5.9f, 20.1f, 5f, 19f, 5f); close()
            moveTo(19f, 21f); horizontalLineTo(8f); verticalLineTo(7f); horizontalLineTo(19f); close()
        }
    }

    val DeleteOutline: ImageVector by lazy {
        vec("DeleteOutline") {
            moveTo(6f, 19f); curveTo(6f, 20.1f, 6.9f, 21f, 8f, 21f); horizontalLineTo(16f)
            curveTo(17.1f, 21f, 18f, 20.1f, 18f, 19f); verticalLineTo(7f); horizontalLineTo(6f); close()
            moveTo(8f, 9f); horizontalLineTo(16f); verticalLineTo(19f); horizontalLineTo(8f); close()
            moveTo(15.5f, 4f); lineTo(14.5f, 3f); horizontalLineTo(9.5f); lineTo(8.5f, 4f)
            horizontalLineTo(5f); verticalLineTo(6f); horizontalLineTo(19f); verticalLineTo(4f); close()
        }
    }

    val ExpandLess: ImageVector by lazy {
        vec("ExpandLess") {
            moveTo(12f, 8f); lineTo(6f, 14f); lineTo(7.41f, 15.41f)
            lineTo(12f, 10.83f); lineTo(16.59f, 15.41f); lineTo(18f, 14f); close()
        }
    }

    val Tune: ImageVector by lazy {
        vec("Tune") {
            moveTo(3f, 17f); verticalLineTo(19f); horizontalLineTo(9f); verticalLineTo(17f); close()
            moveTo(3f, 5f); verticalLineTo(7f); horizontalLineTo(13f); verticalLineTo(5f); close()
            moveTo(13f, 21f); verticalLineTo(19f); horizontalLineTo(21f); verticalLineTo(17f)
            horizontalLineTo(13f); verticalLineTo(15f); horizontalLineTo(11f); verticalLineTo(21f); close()
            moveTo(7f, 9f); verticalLineTo(11f); horizontalLineTo(3f); verticalLineTo(13f)
            horizontalLineTo(7f); verticalLineTo(15f); horizontalLineTo(9f); verticalLineTo(9f); close()
            moveTo(21f, 13f); verticalLineTo(11f); horizontalLineTo(11f); verticalLineTo(13f); close()
            moveTo(15f, 9f); horizontalLineTo(17f); verticalLineTo(7f); horizontalLineTo(21f)
            verticalLineTo(5f); horizontalLineTo(17f); verticalLineTo(3f); horizontalLineTo(15f); close()
        }
    }

    val ScreenRotation: ImageVector by lazy {
        vec("ScreenRotation") {
            moveTo(16.48f, 2.52f); curveTo(19.75f, 4.06f, 22.09f, 7.24f, 22.45f, 11f); horizontalLineTo(23.95f)
            curveTo(23.44f, 4.84f, 18.29f, 0f, 12f, 0f); lineTo(11.34f, 0.03f); lineTo(15.15f, 3.84f); close()
            moveTo(10.23f, 1.75f); curveTo(9.64f, 1.16f, 8.69f, 1.16f, 8.11f, 1.75f)
            lineTo(1.75f, 8.11f); curveTo(1.16f, 8.7f, 1.16f, 9.65f, 1.75f, 10.23f)
            lineTo(13.76f, 22.24f); curveTo(14.35f, 22.83f, 15.3f, 22.83f, 15.88f, 22.24f)
            lineTo(22.24f, 15.88f); curveTo(22.83f, 15.29f, 22.83f, 14.34f, 22.24f, 13.76f); close()
            moveTo(14.83f, 21.19f); lineTo(2.81f, 9.17f); lineTo(9.17f, 2.81f); lineTo(21.19f, 14.83f); close()
        }
    }

    val Mouse: ImageVector by lazy {
        vec("Mouse") {
            moveTo(13f, 1.07f); verticalLineTo(9f); horizontalLineTo(20f)
            curveTo(20f, 4.92f, 16.95f, 1.56f, 13f, 1.07f); close()
            moveTo(4f, 15f); curveTo(4f, 19.42f, 7.58f, 23f, 12f, 23f)
            curveTo(16.42f, 23f, 20f, 19.42f, 20f, 15f); verticalLineTo(11f); horizontalLineTo(4f); close()
            moveTo(11f, 1.07f); curveTo(7.05f, 1.56f, 4f, 4.92f, 4f, 9f); horizontalLineTo(11f); close()
        }
    }

    val TouchApp: ImageVector by lazy {
        vec("TouchApp") {
            moveTo(9f, 11.24f); verticalLineTo(7.5f); curveTo(9f, 6.12f, 10.12f, 5f, 11.5f, 5f)
            curveTo(12.88f, 5f, 14f, 6.12f, 14f, 7.5f); verticalLineTo(11.24f)
            curveTo(15.21f, 10.43f, 16f, 9.06f, 16f, 7.5f); curveTo(16f, 5.01f, 13.99f, 3f, 11.5f, 3f)
            curveTo(9.01f, 3f, 7f, 5.01f, 7f, 7.5f); curveTo(7f, 9.06f, 7.79f, 10.43f, 9f, 11.24f); close()
            moveTo(18.84f, 15.87f); lineTo(14.3f, 13.61f); curveTo(14.08f, 13.5f, 13.84f, 13.45f, 13.6f, 13.45f)
            horizontalLineTo(13f); verticalLineTo(7.5f); curveTo(13f, 6.67f, 12.33f, 6f, 11.5f, 6f)
            curveTo(10.67f, 6f, 10f, 6.67f, 10f, 7.5f); verticalLineTo(18.24f); lineTo(6.57f, 17.52f)
            curveTo(6.05f, 17.41f, 5.52f, 17.57f, 5.14f, 17.95f); lineTo(4.35f, 18.74f)
            lineTo(9.29f, 23.68f); curveTo(9.67f, 24.06f, 10.18f, 24.27f, 10.71f, 24.27f)
            horizontalLineTo(17.5f); curveTo(18.51f, 24.27f, 19.36f, 23.53f, 19.49f, 22.53f)
            lineTo(20.14f, 17.85f); curveTo(20.26f, 17.02f, 19.6f, 16.25f, 18.84f, 15.87f); close()
        }
    }

    val SurroundSound: ImageVector by lazy {
        vec("SurroundSound") {
            moveTo(3f, 9f); verticalLineTo(15f); horizontalLineTo(7f); lineTo(12f, 20f)
            verticalLineTo(4f); lineTo(7f, 9f); close()
            moveTo(16.5f, 12f); curveTo(16.5f, 10.23f, 15.48f, 8.71f, 14f, 7.97f)
            verticalLineTo(16.02f); curveTo(15.48f, 15.29f, 16.5f, 13.77f, 16.5f, 12f); close()
            moveTo(14f, 3.23f); verticalLineTo(5.29f); curveTo(16.89f, 6.15f, 19f, 8.83f, 19f, 12f)
            curveTo(19f, 15.17f, 16.89f, 17.85f, 14f, 18.71f); verticalLineTo(20.77f)
            curveTo(18.01f, 19.86f, 21f, 16.28f, 21f, 12f); curveTo(21f, 7.72f, 18.01f, 4.14f, 14f, 3.23f); close()
        }
    }

    val VolumeOff: ImageVector by lazy {
        vec("VolumeOff") {
            moveTo(16.5f, 12f); curveTo(16.5f, 10.23f, 15.48f, 8.71f, 14f, 7.97f)
            verticalLineTo(10.18f); lineTo(16.45f, 12.63f); curveTo(16.48f, 12.43f, 16.5f, 12.22f, 16.5f, 12f); close()
            moveTo(4.27f, 3f); lineTo(3f, 4.27f); lineTo(7.73f, 9f); horizontalLineTo(3f)
            verticalLineTo(15f); horizontalLineTo(7f); lineTo(12f, 20f); verticalLineTo(13.27f)
            lineTo(16.25f, 17.52f); curveTo(15.58f, 18.04f, 14.83f, 18.45f, 14f, 18.7f)
            verticalLineTo(20.76f); curveTo(15.38f, 20.45f, 16.63f, 19.81f, 17.69f, 18.95f)
            lineTo(19.73f, 21f); lineTo(21f, 19.73f); lineTo(12f, 10.73f); close()
            moveTo(12f, 4f); lineTo(9.91f, 6.09f); lineTo(12f, 8.18f); close()
        }
    }

    val Keyboard: ImageVector by lazy {
        vec("Keyboard") {
            moveTo(20f, 5f); horizontalLineTo(4f); curveTo(2.9f, 5f, 2f, 5.9f, 2f, 7f)
            verticalLineTo(17f); curveTo(2f, 18.1f, 2.9f, 19f, 4f, 19f); horizontalLineTo(20f)
            curveTo(21.1f, 19f, 22f, 18.1f, 22f, 17f); verticalLineTo(7f)
            curveTo(22f, 5.9f, 21.1f, 5f, 20f, 5f); close()
            moveTo(11f, 8f); horizontalLineTo(13f); verticalLineTo(10f); horizontalLineTo(11f); close()
            moveTo(11f, 11f); horizontalLineTo(13f); verticalLineTo(13f); horizontalLineTo(11f); close()
            moveTo(8f, 8f); horizontalLineTo(10f); verticalLineTo(10f); horizontalLineTo(8f); close()
            moveTo(8f, 11f); horizontalLineTo(10f); verticalLineTo(13f); horizontalLineTo(8f); close()
            moveTo(5f, 11f); horizontalLineTo(7f); verticalLineTo(13f); horizontalLineTo(5f); close()
            moveTo(5f, 8f); horizontalLineTo(7f); verticalLineTo(10f); horizontalLineTo(5f); close()
            moveTo(8f, 15f); horizontalLineTo(16f); verticalLineTo(17f); horizontalLineTo(8f); close()
            moveTo(14f, 11f); horizontalLineTo(16f); verticalLineTo(13f); horizontalLineTo(14f); close()
            moveTo(14f, 8f); horizontalLineTo(16f); verticalLineTo(10f); horizontalLineTo(14f); close()
            moveTo(17f, 11f); horizontalLineTo(19f); verticalLineTo(13f); horizontalLineTo(17f); close()
            moveTo(17f, 8f); horizontalLineTo(19f); verticalLineTo(10f); horizontalLineTo(17f); close()
        }
    }

    val Layers: ImageVector by lazy {
        vec("Layers") {
            moveTo(11.99f, 18.54f); lineTo(4.62f, 12.81f); lineTo(3f, 14.07f)
            lineTo(12f, 21.07f); lineTo(21f, 14.07f); lineTo(19.37f, 12.8f); close()
            moveTo(12f, 16f); lineTo(19.36f, 10.27f); lineTo(21f, 9f)
            lineTo(12f, 2f); lineTo(3f, 9f); lineTo(4.63f, 10.27f); close()
        }
    }

    val PowerSettingsNew: ImageVector by lazy {
        vec("PowerSettingsNew") {
            moveTo(13f, 3f); horizontalLineTo(11f); verticalLineTo(13f); horizontalLineTo(13f); close()
            moveTo(17.83f, 5.17f); lineTo(16.41f, 6.59f)
            curveTo(17.99f, 7.86f, 19f, 9.81f, 19f, 12f); curveTo(19f, 15.87f, 15.87f, 19f, 12f, 19f)
            curveTo(8.13f, 19f, 5f, 15.87f, 5f, 12f); curveTo(5f, 9.81f, 6.01f, 7.86f, 7.58f, 6.58f)
            lineTo(6.17f, 5.17f); curveTo(4.23f, 6.82f, 3f, 9.26f, 3f, 12f)
            curveTo(3f, 16.97f, 7.03f, 21f, 12f, 21f); curveTo(16.97f, 21f, 21f, 16.97f, 21f, 12f)
            curveTo(21f, 9.26f, 19.77f, 6.82f, 17.83f, 5.17f); close()
        }
    }

    val VisibilityOff: ImageVector by lazy {
        vec("VisibilityOff") {
            moveTo(12f, 7f); curveTo(14.76f, 7f, 17f, 9.24f, 17f, 12f)
            curveTo(17f, 12.65f, 16.87f, 13.26f, 16.64f, 13.83f); lineTo(19.56f, 16.75f)
            curveTo(21.07f, 15.49f, 22.26f, 13.86f, 22.99f, 12f)
            curveTo(21.26f, 7.61f, 16.99f, 4.5f, 11.99f, 4.5f)
            curveTo(10.59f, 4.5f, 9.25f, 4.75f, 8.01f, 5.2f); lineTo(10.17f, 7.36f)
            curveTo(10.74f, 7.13f, 11.35f, 7f, 12f, 7f); close()
            moveTo(2f, 4.27f); lineTo(4.28f, 6.55f); lineTo(4.74f, 7.01f)
            curveTo(3.08f, 8.3f, 1.78f, 10.02f, 1f, 12f)
            curveTo(2.73f, 16.39f, 7f, 19.5f, 12f, 19.5f)
            curveTo(13.55f, 19.5f, 15.03f, 19.2f, 16.38f, 18.66f); lineTo(16.8f, 19.08f)
            lineTo(19.73f, 22f); lineTo(21f, 20.73f); lineTo(3.27f, 3f); lineTo(2f, 4.27f); close()
            moveTo(7.53f, 9.8f); lineTo(9.08f, 11.35f)
            curveTo(9.03f, 11.56f, 9f, 11.78f, 9f, 12f)
            curveTo(9f, 13.66f, 10.34f, 15f, 12f, 15f)
            curveTo(12.22f, 15f, 12.44f, 14.97f, 12.65f, 14.92f); lineTo(14.2f, 16.47f)
            curveTo(13.53f, 16.8f, 12.79f, 17f, 12f, 17f)
            curveTo(9.24f, 17f, 7f, 14.76f, 7f, 12f)
            curveTo(7f, 11.21f, 7.2f, 10.47f, 7.53f, 9.8f); close()
        }
    }

    val Videocam: ImageVector by lazy {
        vec("Videocam") {
            moveTo(17f, 10.5f); verticalLineTo(7f)
            curveTo(17f, 6.45f, 16.55f, 6f, 16f, 6f); horizontalLineTo(4f)
            curveTo(3.45f, 6f, 3f, 6.45f, 3f, 7f); verticalLineTo(17f)
            curveTo(3f, 17.55f, 3.45f, 18f, 4f, 18f); horizontalLineTo(16f)
            curveTo(16.55f, 18f, 17f, 17.55f, 17f, 17f); verticalLineTo(13.5f)
            lineTo(21f, 17.5f); verticalLineTo(6.5f); lineTo(17f, 10.5f); close()
        }
    }

    val VideocamOff: ImageVector by lazy {
        vec("VideocamOff") {
            moveTo(21f, 6.5f); lineTo(17f, 10.5f); verticalLineTo(7f)
            curveTo(17f, 6.45f, 16.55f, 6f, 16f, 6f); horizontalLineTo(9.82f)
            lineTo(21f, 17.18f); verticalLineTo(6.5f); close()
            moveTo(3.27f, 2f); lineTo(2f, 3.27f); lineTo(4.73f, 6f); horizontalLineTo(4f)
            curveTo(3.45f, 6f, 3f, 6.45f, 3f, 7f); verticalLineTo(17f)
            curveTo(3f, 17.55f, 3.45f, 18f, 4f, 18f); horizontalLineTo(16f)
            curveTo(16.21f, 18f, 16.39f, 17.92f, 16.54f, 17.82f)
            lineTo(19.73f, 21f); lineTo(21f, 19.73f); lineTo(3.27f, 2f); close()
        }
    }

    val Mic: ImageVector by lazy {
        vec("Mic") {
            moveTo(12f, 14f); curveTo(13.66f, 14f, 15f, 12.66f, 15f, 11f); verticalLineTo(5f)
            curveTo(15f, 3.34f, 13.66f, 2f, 12f, 2f); curveTo(10.34f, 2f, 9f, 3.34f, 9f, 5f)
            verticalLineTo(11f); curveTo(9f, 12.66f, 10.34f, 14f, 12f, 14f); close()
            moveTo(17f, 11f); curveTo(17f, 13.76f, 14.76f, 16f, 12f, 16f)
            curveTo(9.24f, 16f, 7f, 13.76f, 7f, 11f); horizontalLineTo(5f)
            curveTo(5f, 14.53f, 7.61f, 17.43f, 11f, 17.92f); verticalLineTo(21f); horizontalLineTo(13f)
            verticalLineTo(17.92f); curveTo(16.39f, 17.43f, 19f, 14.53f, 19f, 11f); horizontalLineTo(17f); close()
        }
    }

    val MicOff: ImageVector by lazy {
        vec("MicOff") {
            moveTo(19f, 11f); horizontalLineTo(17.3f); curveTo(17.3f, 11.74f, 17.14f, 12.43f, 16.87f, 13.05f)
            lineTo(18.1f, 14.28f); curveTo(18.66f, 13.3f, 19f, 12.19f, 19f, 11f); close()
            moveTo(14.98f, 11.17f); curveTo(14.98f, 11.11f, 15f, 11.06f, 15f, 11f); verticalLineTo(5f)
            curveTo(15f, 3.34f, 13.66f, 2f, 12f, 2f); curveTo(10.34f, 2f, 9f, 3.34f, 9f, 5f)
            verticalLineTo(5.18f); lineTo(14.98f, 11.17f); close()
            moveTo(4.27f, 3f); lineTo(3f, 4.27f); lineTo(9.01f, 10.28f); verticalLineTo(11f)
            curveTo(9.01f, 12.66f, 10.34f, 14f, 12f, 14f); curveTo(12.22f, 14f, 12.44f, 13.97f, 12.65f, 13.92f)
            lineTo(14.31f, 15.58f); curveTo(13.6f, 15.91f, 12.81f, 16.1f, 12f, 16.1f)
            curveTo(9.24f, 16.1f, 6.7f, 14f, 6.7f, 11f); horizontalLineTo(5f)
            curveTo(5f, 14.41f, 7.72f, 17.23f, 11f, 17.72f); verticalLineTo(21f); horizontalLineTo(13f)
            verticalLineTo(17.72f); curveTo(13.91f, 17.59f, 14.77f, 17.27f, 15.54f, 16.82f)
            lineTo(19.73f, 21f); lineTo(21f, 19.73f); lineTo(4.27f, 3f); close()
        }
    }

    val Visibility: ImageVector by lazy {
        vec("Visibility") {
            moveTo(12f, 4.5f)
            curveTo(7f, 4.5f, 2.73f, 7.61f, 1f, 12f)
            curveTo(2.73f, 16.39f, 7f, 19.5f, 12f, 19.5f)
            curveTo(17f, 19.5f, 21.27f, 16.39f, 23f, 12f)
            curveTo(21.27f, 7.61f, 17f, 4.5f, 12f, 4.5f); close()
            moveTo(12f, 17f)
            curveTo(9.24f, 17f, 7f, 14.76f, 7f, 12f)
            curveTo(7f, 9.24f, 9.24f, 7f, 12f, 7f)
            curveTo(14.76f, 7f, 17f, 9.24f, 17f, 12f)
            curveTo(17f, 14.76f, 14.76f, 17f, 12f, 17f); close()
            moveTo(12f, 9f)
            curveTo(10.34f, 9f, 9f, 10.34f, 9f, 12f)
            curveTo(9f, 13.66f, 10.34f, 15f, 12f, 15f)
            curveTo(13.66f, 15f, 15f, 13.66f, 15f, 12f)
            curveTo(15f, 10.34f, 13.66f, 9f, 12f, 9f); close()
        }
    }

    val ZoomIn: ImageVector by lazy {
        vec("ZoomIn") {
            moveTo(15.5f, 14f); horizontalLineTo(14.71f); lineTo(14.43f, 13.73f)
            curveTo(15.41f, 12.59f, 16f, 11.11f, 16f, 9.5f)
            curveTo(16f, 5.91f, 13.09f, 3f, 9.5f, 3f)
            curveTo(5.91f, 3f, 3f, 5.91f, 3f, 9.5f)
            curveTo(3f, 13.09f, 5.91f, 16f, 9.5f, 16f)
            curveTo(11.11f, 16f, 12.59f, 15.41f, 13.73f, 14.43f)
            lineTo(14f, 14.71f); verticalLineTo(15.5f); lineTo(19f, 20.49f)
            lineTo(20.49f, 19f); lineTo(15.5f, 14f); close()
            moveTo(9.5f, 14f)
            curveTo(7.01f, 14f, 5f, 11.99f, 5f, 9.5f)
            curveTo(5f, 7.01f, 7.01f, 5f, 9.5f, 5f)
            curveTo(11.99f, 5f, 14f, 7.01f, 14f, 9.5f)
            curveTo(14f, 11.99f, 11.99f, 14f, 9.5f, 14f); close()
            moveTo(12f, 10f); horizontalLineTo(10f); verticalLineTo(12f); horizontalLineTo(9f)
            verticalLineTo(10f); horizontalLineTo(7f); verticalLineTo(9f); horizontalLineTo(9f)
            verticalLineTo(7f); horizontalLineTo(10f); verticalLineTo(9f); horizontalLineTo(12f); close()
        }
    }
}
