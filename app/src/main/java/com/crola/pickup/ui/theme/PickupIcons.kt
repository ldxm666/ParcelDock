package com.crola.pickup.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Hand-drawn 24dp line icons for the three glyphs the stock core set does not ship.
 * Stroke-based so they tint, scale and stay on the 1.7 optical weight of the product.
 */
private fun strokeIcon(name: String, width: Float = 1.7f, pathBuilder: PathBuilder.() -> Unit): ImageVector =
    ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = width,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = pathBuilder,
        )
    }.build()

object PickupIcons {
    /** Two stacked sheets — "copy". */
    val Copy: ImageVector by lazy {
        strokeIcon("Copy") {
            // front sheet, clockwise from the top-left corner
            moveTo(10f, 8f)
            lineTo(18f, 8f)
            arcTo(2f, 2f, 0f, false, true, 20f, 10f)
            lineTo(20f, 18f)
            arcTo(2f, 2f, 0f, false, true, 18f, 20f)
            lineTo(10f, 20f)
            arcTo(2f, 2f, 0f, false, true, 8f, 18f)
            lineTo(8f, 10f)
            arcTo(2f, 2f, 0f, false, true, 10f, 8f)
            close()
            // back sheet, counter-clockwise
            moveTo(16f, 8f)
            lineTo(16f, 6f)
            arcTo(2f, 2f, 0f, false, false, 14f, 4f)
            lineTo(6f, 4f)
            arcTo(2f, 2f, 0f, false, false, 4f, 6f)
            lineTo(4f, 14f)
            arcTo(2f, 2f, 0f, false, false, 6f, 16f)
            lineTo(8f, 16f)
        }
    }

    /** Arrow leaving a box — "open in host app". */
    val OpenExternal: ImageVector by lazy {
        strokeIcon("OpenExternal") {
            moveTo(14f, 4f)
            lineTo(20f, 4f)
            lineTo(20f, 10f)
            moveTo(20f, 4f)
            lineTo(11f, 13f)
            moveTo(18f, 14f)
            lineTo(18f, 18f)
            arcTo(2f, 2f, 0f, false, true, 16f, 20f)
            lineTo(6f, 20f)
            arcTo(2f, 2f, 0f, false, true, 4f, 18f)
            lineTo(4f, 8f)
            arcTo(2f, 2f, 0f, false, true, 6f, 6f)
            lineTo(10f, 6f)
        }
    }

    /** Three rails with slider keys — "配置". */
    val Tune: ImageVector by lazy {
        strokeIcon("Tune") {
            moveTo(3f, 6f)
            lineTo(21f, 6f)
            moveTo(9f, 3.6f)
            lineTo(9f, 8.4f)
            moveTo(3f, 12f)
            lineTo(21f, 12f)
            moveTo(15f, 9.6f)
            lineTo(15f, 14.4f)
            moveTo(3f, 18f)
            lineTo(21f, 18f)
            moveTo(7f, 15.6f)
            lineTo(7f, 20.4f)
        }
    }

    /** A parcel box with its tape seam — the 取件 tab. */
    val Parcel: ImageVector by lazy {
        strokeIcon("Parcel") {
            moveTo(3f, 7.5f)
            lineTo(12f, 3.5f)
            lineTo(21f, 7.5f)
            lineTo(21f, 16.5f)
            lineTo(12f, 20.5f)
            lineTo(3f, 16.5f)
            close()
            moveTo(3f, 7.5f)
            lineTo(12f, 11.5f)
            lineTo(21f, 7.5f)
            moveTo(12f, 11.5f)
            lineTo(12f, 20.5f)
        }
    }

    /** Parcel box with three speed lines — 运输中, not yet at the station. */
    val TransitParcel: ImageVector by lazy {
        strokeIcon("TransitParcel") {
            // box, slightly narrowed to leave room for the speed lines on the left
            moveTo(9f, 7.6f)
            lineTo(15f, 4.6f)
            lineTo(21f, 7.4f)
            lineTo(21f, 15.6f)
            lineTo(15f, 18.8f)
            lineTo(9f, 15.6f)
            close()
            // tape seam
            moveTo(9f, 7.6f)
            lineTo(15f, 10.6f)
            lineTo(21f, 7.4f)
            moveTo(15f, 10.6f)
            lineTo(15f, 18.8f)
            // speed lines
            moveTo(3.2f, 9.4f)
            lineTo(6.6f, 9.4f)
            moveTo(4.2f, 12.2f)
            lineTo(6.6f, 12.2f)
            moveTo(3.2f, 15f)
            lineTo(6.6f, 15f)
        }
    }

    /** Parcel box with a tick on the front face — 已取件, no pickup code to print. */
    val ParcelPicked: ImageVector by lazy {
        strokeIcon("ParcelPicked") {
            moveTo(3f, 7.5f)
            lineTo(12f, 3.5f)
            lineTo(21f, 7.5f)
            lineTo(21f, 16.5f)
            lineTo(12f, 20.5f)
            lineTo(3f, 16.5f)
            close()
            // tape seam + short centre fold, leaving the front face open for the tick
            moveTo(3f, 7.5f)
            lineTo(12f, 11.5f)
            lineTo(21f, 7.5f)
            moveTo(12f, 11.5f)
            lineTo(12f, 14.4f)
            // tick
            moveTo(8.4f, 15.5f)
            lineTo(10.9f, 18f)
            lineTo(15.8f, 12.6f)
        }
    }

    /** Chevron-left — back from a standalone login page. */
    val Back: ImageVector by lazy {
        strokeIcon("Back") {
            moveTo(15f, 5f)
            lineTo(8f, 12f)
            lineTo(15f, 19f)
        }
    }

    /** Chevron-right — a row that opens something. */
    val ChevronRight: ImageVector by lazy {
        strokeIcon("ChevronRight") {
            moveTo(9f, 5f)
            lineTo(16f, 12f)
            lineTo(9f, 19f)
        }
    }

    /** Cross — close / dismiss. */
    val Close: ImageVector by lazy {
        strokeIcon("Close") {
            moveTo(6f, 6f)
            lineTo(18f, 18f)
            moveTo(18f, 6f)
            lineTo(6f, 18f)
        }
    }

    /** Tick — success / done. */
    val Check: ImageVector by lazy {
        strokeIcon("Check") {
            moveTo(5f, 12.5f)
            lineTo(10f, 17.5f)
            lineTo(19f, 7f)
        }
    }

    /** Trash can — destructive action. */
    val Delete: ImageVector by lazy {
        strokeIcon("Delete") {
            moveTo(4f, 7f)
            lineTo(20f, 7f)
            moveTo(9f, 7f)
            lineTo(9f, 4.5f)
            lineTo(15f, 4.5f)
            lineTo(15f, 7f)
            moveTo(6.5f, 7f)
            lineTo(7.5f, 20f)
            lineTo(16.5f, 20f)
            lineTo(17.5f, 7f)
            moveTo(10f, 10.5f)
            lineTo(10f, 17f)
            moveTo(14f, 10.5f)
            lineTo(14f, 17f)
        }
    }

    /** Handset — phone number input. */
    val Phone: ImageVector by lazy {
        strokeIcon("Phone") {
            moveTo(7f, 3f)
            lineTo(17f, 3f)
            arcTo(2f, 2f, 0f, false, true, 19f, 5f)
            lineTo(19f, 19f)
            arcTo(2f, 2f, 0f, false, true, 17f, 21f)
            lineTo(7f, 21f)
            arcTo(2f, 2f, 0f, false, true, 5f, 19f)
            lineTo(5f, 5f)
            arcTo(2f, 2f, 0f, false, true, 7f, 3f)
            close()
            moveTo(10f, 18f)
            lineTo(14f, 18f)
        }
    }

    /** Paper plane — send the SMS code request. */
    val Send: ImageVector by lazy {
        strokeIcon("Send") {
            moveTo(21f, 3f)
            lineTo(14f, 21f)
            lineTo(11f, 13f)
            lineTo(3f, 10f)
            close()
            moveTo(21f, 3f)
            lineTo(11f, 13f)
        }
    }

    /** Head and shoulders — the 我的 tab. */
    val Account: ImageVector by lazy {
        strokeIcon("Account") {
            moveTo(15.2f, 8f)
            arcTo(3.2f, 3.2f, 0f, false, true, 8.8f, 8f)
            arcTo(3.2f, 3.2f, 0f, false, true, 15.2f, 8f)
            close()
            moveTo(4.5f, 20f)
            curveTo(4.5f, 15.5f, 8f, 13.2f, 12f, 13.2f)
            curveTo(16f, 13.2f, 19.5f, 15.5f, 19.5f, 20f)
        }
    }

    /** Four corner brackets with center scan beam — floating screen capture OCR. */
    val Scan: ImageVector by lazy {
        strokeIcon("Scan") {
            // top-left corner
            moveTo(4f, 8.5f)
            lineTo(4f, 5.8f)
            arcTo(1.8f, 1.8f, 0f, false, true, 5.8f, 4f)
            lineTo(8.5f, 4f)
            // top-right corner
            moveTo(15.5f, 4f)
            lineTo(18.2f, 4f)
            arcTo(1.8f, 1.8f, 0f, false, true, 20f, 5.8f)
            lineTo(20f, 8.5f)
            // bottom-right corner
            moveTo(20f, 15.5f)
            lineTo(20f, 18.2f)
            arcTo(1.8f, 1.8f, 0f, false, true, 18.2f, 20f)
            lineTo(15.5f, 20f)
            // bottom-left corner
            moveTo(8.5f, 20f)
            lineTo(5.8f, 20f)
            arcTo(1.8f, 1.8f, 0f, false, true, 4f, 18.2f)
            lineTo(4f, 15.5f)
            // horizontal scan line
            moveTo(6.5f, 12f)
            lineTo(17.5f, 12f)
        }
    }

    /** Minimalist 1D barcode bars — outbound barcode. */
    val Barcode: ImageVector by lazy {
        strokeIcon("Barcode") {
            moveTo(4f, 6f); lineTo(4f, 18f)
            moveTo(7.5f, 6f); lineTo(7.5f, 18f)
            moveTo(11f, 6f); lineTo(11f, 18f)
            moveTo(14.5f, 6f); lineTo(14.5f, 18f)
            moveTo(17.5f, 6f); lineTo(17.5f, 18f)
            moveTo(20f, 6f); lineTo(20f, 18f)
        }
    }

    /** Diagonal expand arrows — fullscreen bright barcode. */
    val Expand: ImageVector by lazy {
        strokeIcon("Expand") {
            moveTo(14.5f, 4.5f); lineTo(19.5f, 4.5f); lineTo(19.5f, 9.5f)
            moveTo(19.5f, 4.5f); lineTo(13.5f, 10.5f)
            moveTo(9.5f, 19.5f); lineTo(4.5f, 19.5f); lineTo(4.5f, 14.5f)
            moveTo(4.5f, 19.5f); lineTo(10.5f, 13.5f)
        }
    }

    /** Minimal pencil — edit custom outbound code. */
    val Edit: ImageVector by lazy {
        strokeIcon("Edit") {
            moveTo(15.2f, 4.8f)
            lineTo(19.2f, 8.8f)
            lineTo(9.2f, 18.8f)
            lineTo(4.5f, 19.5f)
            lineTo(5.2f, 14.8f)
            close()
        }
    }

    /** Down chevron — collapse / expand toggle. */
    val ChevronDown: ImageVector by lazy {
        strokeIcon("ChevronDown") {
            moveTo(6f, 9f)
            lineTo(12f, 15f)
            lineTo(18f, 9f)
        }
    }
}
