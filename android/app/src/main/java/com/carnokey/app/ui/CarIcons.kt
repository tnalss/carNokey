package com.carnokey.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * 24dp 뷰포트 · 1.75 스트로크 · 라운드 캡/조인으로 통일된 커스텀 라인 아이콘 세트
 */
object CarIcons {

    private fun buildIcon(
        name: String,
        block: ImageVector.Builder.() -> Unit
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply(block).build()

    private val Stroke = SolidColor(Color.Black)

    val Lock: ImageVector by lazy {
        buildIcon("Lock") {
            path(
                fill = null,
                stroke = Stroke,
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                // 본체
                moveTo(6.5f, 10.5f)
                lineTo(17.5f, 10.5f)
                quadTo(19f, 10.5f, 19f, 12f)
                lineTo(19f, 18.5f)
                quadTo(19f, 20f, 17.5f, 20f)
                lineTo(6.5f, 20f)
                quadTo(5f, 20f, 5f, 18.5f)
                lineTo(5f, 12f)
                quadTo(5f, 10.5f, 6.5f, 10.5f)
                close()
                // 닫힌 고리
                moveTo(8.5f, 10.5f)
                lineTo(8.5f, 7.5f)
                arcTo(3.5f, 3.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 15.5f, 7.5f)
                lineTo(15.5f, 10.5f)
                // 열쇠구멍 포인트
                moveTo(12f, 14.2f)
                lineTo(12f, 16.4f)
            }
        }
    }

    val Unlock: ImageVector by lazy {
        buildIcon("Unlock") {
            path(
                fill = null,
                stroke = Stroke,
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                // 본체
                moveTo(6.5f, 10.5f)
                lineTo(17.5f, 10.5f)
                quadTo(19f, 10.5f, 19f, 12f)
                lineTo(19f, 18.5f)
                quadTo(19f, 20f, 17.5f, 20f)
                lineTo(6.5f, 20f)
                quadTo(5f, 20f, 5f, 18.5f)
                lineTo(5f, 12f)
                quadTo(5f, 10.5f, 6.5f, 10.5f)
                close()
                // 열린 고리
                moveTo(8.5f, 10.5f)
                lineTo(8.5f, 7.2f)
                arcTo(3.5f, 3.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 15.4f, 6.3f)
                // 열쇠구멍 포인트
                moveTo(12f, 14.2f)
                lineTo(12f, 16.4f)
            }
        }
    }

    val EngineStart: ImageVector by lazy {
        buildIcon("EngineStart") {
            path(
                fill = null,
                stroke = Stroke,
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(12f, 3.5f)
                lineTo(12f, 11.5f)
                moveTo(6.9f, 6.9f)
                arcTo(7.4f, 7.4f, 0f, isMoreThanHalf = true, isPositiveArc = false, 17.1f, 6.9f)
            }
        }
    }

    val Trunk: ImageVector by lazy {
        buildIcon("Trunk") {
            path(
                fill = null,
                stroke = Stroke,
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                // SUV 후면 차체 하단
                moveTo(3.5f, 16.5f)
                lineTo(20.5f, 16.5f)
                lineTo(20.5f, 12.2f)
                lineTo(17.2f, 12.2f)
                lineTo(15.2f, 8.2f)
                lineTo(8.2f, 8.2f)
                // 열린 테일게이트
                moveTo(3.5f, 16.5f)
                lineTo(3.5f, 12.5f)
                lineTo(8.2f, 8.2f)
                moveTo(3.5f, 12.5f)
                lineTo(6.4f, 6.0f)
                // 휠
                moveTo(7.2f, 18.2f)
                lineTo(7.2f, 18.21f)
                moveTo(16.8f, 18.2f)
                lineTo(16.8f, 18.21f)
            }
        }
    }

    val KeyPower: ImageVector by lazy {
        buildIcon("KeyPower") {
            path(
                fill = null,
                stroke = Stroke,
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(8.2f, 12f)
                arcTo(3.6f, 3.6f, 0f, isMoreThanHalf = true, isPositiveArc = true, 8.19f, 12f)
                close()
                moveTo(11.8f, 12f)
                lineTo(20.5f, 12f)
                moveTo(17.5f, 12f)
                lineTo(17.5f, 15.2f)
                moveTo(20.2f, 12f)
                lineTo(20.2f, 14.3f)
            }
        }
    }

    val Refresh: ImageVector by lazy {
        buildIcon("Refresh") {
            path(
                fill = null,
                stroke = Stroke,
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(19.5f, 12f)
                arcTo(7.5f, 7.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 17.3f, 6.7f)
                moveTo(19.5f, 4.5f)
                lineTo(19.5f, 8.3f)
                lineTo(15.7f, 8.3f)
            }
        }
    }

    val Radar: ImageVector by lazy {
        buildIcon("Radar") {
            path(
                fill = null,
                stroke = Stroke,
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(12f, 12f)
                lineTo(12f, 12.01f)
                moveTo(8.4f, 8.4f)
                arcTo(5.1f, 5.1f, 0f, isMoreThanHalf = false, isPositiveArc = false, 8.4f, 15.6f)
                moveTo(15.6f, 8.4f)
                arcTo(5.1f, 5.1f, 0f, isMoreThanHalf = false, isPositiveArc = true, 15.6f, 15.6f)
                moveTo(5.6f, 5.6f)
                arcTo(9.0f, 9.0f, 0f, isMoreThanHalf = false, isPositiveArc = false, 5.6f, 18.4f)
                moveTo(18.4f, 5.6f)
                arcTo(9.0f, 9.0f, 0f, isMoreThanHalf = false, isPositiveArc = true, 18.4f, 18.4f)
            }
        }
    }

    val ShieldAlert: ImageVector by lazy {
        buildIcon("ShieldAlert") {
            path(
                fill = null,
                stroke = Stroke,
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(12f, 3.2f)
                lineTo(19f, 6.2f)
                lineTo(19f, 11.4f)
                quadTo(19f, 16.9f, 12f, 20.6f)
                quadTo(5f, 16.9f, 5f, 11.4f)
                lineTo(5f, 6.2f)
                close()
                moveTo(12f, 8.5f)
                lineTo(12f, 12.8f)
                moveTo(12f, 15.8f)
                lineTo(12f, 15.82f)
            }
        }
    }

    val Settings: ImageVector by lazy {
        buildIcon("Settings") {
            path(
                fill = null,
                stroke = Stroke,
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                // 미니멀 슬라이더 튜닝 아이콘 (설정/거리 튜닝 시트 직관적 표현)
                moveTo(4f, 7f); lineTo(20f, 7f)
                moveTo(4f, 12f); lineTo(20f, 12f)
                moveTo(4f, 17f); lineTo(20f, 17f)
                moveTo(9f, 5f); lineTo(9f, 9f)
                moveTo(15.5f, 10f); lineTo(15.5f, 14f)
                moveTo(10.5f, 15f); lineTo(10.5f, 19f)
            }
        }
    }

    val Valet: ImageVector by lazy {
        buildIcon("Valet") {
            path(
                fill = null,
                stroke = Stroke,
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(12f, 3.8f)
                arcTo(8.2f, 8.2f, 0f, isMoreThanHalf = true, isPositiveArc = true, 11.99f, 3.8f)
                close()
                moveTo(12f, 7.6f)
                lineTo(12f, 12.2f)
                lineTo(15.2f, 14.0f)
            }
        }
    }
}
