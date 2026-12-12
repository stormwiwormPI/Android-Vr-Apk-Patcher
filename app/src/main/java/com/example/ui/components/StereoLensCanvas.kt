package com.example.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import com.example.model.VrPatchConfig
import kotlin.math.cos
import kotlin.math.sin

enum class PreviewHandGesture(val label: String) {
    OPEN_PALM("Open Palm"),
    PINCH("Pinch"),
    GRAB("Grab"),
}

/**
 * Calm, high-clarity Stereoscopic Split-Screen VR Optics renderer with Brown-Conrady radial barrel
 * curvature distortion (k1, k2), IPD lens separation, live gyroscope yaw/pitch/roll grid, and
 * subtle articulated hand-tracking preview.
 */
@Composable
fun StereoLensCanvas(
    config: VrPatchConfig,
    yawDeg: Float,
    pitchDeg: Float,
    rollDeg: Float,
    handGesture: PreviewHandGesture = PreviewHandGesture.OPEN_PALM,
    showHudElements: Boolean = true,
    onManualDrag: ((deltaYaw: Float, deltaPitch: Float) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val dragModifier = if (onManualDrag != null) {
        Modifier.pointerInput(Unit) {
            detectDragGestures { change, dragAmount ->
                change.consume()
                onManualDrag(dragAmount.x * 0.25f, dragAmount.y * 0.25f)
            }
        }
    } else {
        Modifier
    }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .then(dragModifier),
    ) {
        // Soft slate optical housing background
        drawRect(color = Color(0xFF1A2029))

        val halfW = size.width / 2f
        val eyeHeight = size.height
        val ipdNorm = ((config.ipdMm - 63f) / 140f).coerceIn(-0.12f, 0.12f)

        drawEyeViewport(
            eyeIndex = 0,
            viewportLeft = 0f,
            viewportWidth = halfW,
            viewportHeight = eyeHeight,
            centerOffsetNorm = ipdNorm,
            config = config,
            yawDeg = yawDeg,
            pitchDeg = pitchDeg,
            rollDeg = rollDeg,
            handGesture = handGesture,
            showHudElements = showHudElements,
        )

        drawEyeViewport(
            eyeIndex = 1,
            viewportLeft = halfW,
            viewportWidth = halfW,
            viewportHeight = eyeHeight,
            centerOffsetNorm = -ipdNorm,
            config = config,
            yawDeg = yawDeg,
            pitchDeg = pitchDeg,
            rollDeg = rollDeg,
            handGesture = handGesture,
            showHudElements = showHudElements,
        )

        // Clean center divider
        drawLine(
            color = Color(0xFF333F4F),
            start = Offset(halfW, 10f),
            end = Offset(halfW, eyeHeight - 10f),
            strokeWidth = 1.5f,
        )
    }
}

private fun DrawScope.drawEyeViewport(
    eyeIndex: Int,
    viewportLeft: Float,
    viewportWidth: Float,
    viewportHeight: Float,
    centerOffsetNorm: Float,
    config: VrPatchConfig,
    yawDeg: Float,
    pitchDeg: Float,
    rollDeg: Float,
    handGesture: PreviewHandGesture,
    showHudElements: Boolean,
) {
    val padding = minOf(viewportWidth, viewportHeight) * 0.06f
    val lensRadiusX = (viewportWidth * 0.5f) - padding
    val lensRadiusY = (viewportHeight * 0.5f) - padding
    val cx = viewportLeft + viewportWidth * (0.5f + centerOffsetNorm)
    val cy = viewportHeight * 0.5f
    val eyeParallax = if (eyeIndex == 0) -0.042f else 0.042f

    val aperturePath = buildCurvedAperturePath(
        cx = cx,
        cy = cy,
        rx = lensRadiusX,
        ry = lensRadiusY,
        k1 = if (config.enableSplitScreen) config.curvatureK1 else 0f,
        k2 = if (config.enableSplitScreen) config.curvatureK2 else 0f,
    )

    clipPath(aperturePath) {
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(Color(0xFF283546), Color(0xFF1F2835), Color(0xFF171E28)),
                center = Offset(cx, cy),
                radius = maxOf(lensRadiusX, lensRadiusY) * 1.15f,
            ),
            topLeft = Offset(viewportLeft, 0f),
            size = Size(viewportWidth, viewportHeight),
        )

        val fovScale = (96f / config.fovDegrees.coerceIn(70f, 120f))
        val sens = if (config.enableGyroscope) config.gyroSensitivity else 0f
        val panX = ((yawDeg * sens) / 48f).coerceIn(-1.4f, 1.4f)
        val panY = ((pitchDeg * sens) / 48f).coerceIn(-1.2f, 1.2f)
        val rollRad = Math.toRadians((rollDeg * sens * 0.65f).toDouble()).toFloat()
        val cosR = cos(rollRad)
        val sinR = sin(rollRad)

        fun project(nx: Float, ny: Float, depthShift: Float = 0f, chromaScale: Float = 1f): Offset {
            val sx = (nx + panX + eyeParallax * depthShift) * fovScale
            val sy = (ny + panY) * fovScale
            val rxRot = sx * cosR - sy * sinR
            val ryRot = sx * sinR + sy * cosR
            val warped = if (config.enableSplitScreen) {
                applyBarrelWarp(rxRot, ryRot, config.curvatureK1, config.curvatureK2, chromaScale)
            } else {
                Offset(rxRot * chromaScale, ryRot * chromaScale)
            }
            return Offset(cx + warped.x * lensRadiusX, cy + warped.y * lensRadiusY)
        }

        val gridSteps = 6
        val samples = 16
        val gridColor = Color(0xFF94A3B8).copy(alpha = 0.22f)
        val horizonColor = Color(0xFF93C5FD).copy(alpha = 0.55f)

        for (i in -gridSteps..gridSteps) {
            val gx = i / 4.0f
            val path = Path()
            for (s in 0..samples) {
                val gy = -1.4f + (2.8f * s / samples)
                val pt = project(gx, gy, depthShift = 0.35f)
                if (s == 0) path.moveTo(pt.x, pt.y) else path.lineTo(pt.x, pt.y)
            }
            drawPath(path, color = gridColor, style = Stroke(width = if (i == 0) 1.6f else 1f))
        }

        for (j in -gridSteps..gridSteps) {
            val gy = j / 4.0f
            val path = Path()
            for (s in 0..samples) {
                val gx = -1.5f + (3.0f * s / samples)
                val pt = project(gx, gy, depthShift = 0.35f)
                if (s == 0) path.moveTo(pt.x, pt.y) else path.lineTo(pt.x, pt.y)
            }
            val isHorizon = j == 0
            drawPath(
                path = path,
                color = if (isHorizon) horizonColor else gridColor,
                style = Stroke(width = if (isHorizon) 1.8f else 1f),
            )
        }

        if (showHudElements) {
            drawCurvedSpatialPanel(
                project = { x, y, c -> project(x, y, depthShift = 1.0f, chromaScale = c) },
                chromaticAberration = config.chromaticAberrationFix && config.enableSplitScreen,
            )

            val reticle = project(0f, 0f, depthShift = 1.2f)
            drawCircle(
                color = Color(0xFFE2E8F0).copy(alpha = 0.85f),
                radius = 4f,
                center = reticle,
                style = Stroke(width = 1.5f),
            )
        }

        if (config.enableHandTracking && showHudElements) {
            drawHandSkeleton(
                isRightHand = eyeIndex == 1,
                gesture = handGesture,
                project = { x, y -> project(x, y, depthShift = 1.8f) },
            )
        }

        drawRect(
            brush = Brush.radialGradient(
                colorStops = arrayOf(
                    0.0f to Color.Transparent,
                    0.78f to Color.Transparent,
                    1.0f to Color(0x990F141B),
                ),
                center = Offset(cx, cy),
                radius = maxOf(lensRadiusX, lensRadiusY) * 1.05f,
            ),
            topLeft = Offset(viewportLeft, 0f),
            size = Size(viewportWidth, viewportHeight),
        )
    }

    drawPath(
        path = aperturePath,
        color = if (config.enableSplitScreen) Color(0xFF64748B).copy(alpha = 0.7f) else Color(0xFF475569),
        style = Stroke(width = 1.8f),
    )
}

private fun DrawScope.drawCurvedSpatialPanel(
    project: (Float, Float, Float) -> Offset,
    chromaticAberration: Boolean,
) {
    fun buildPanelPath(chroma: Float): Path {
        val left = -0.40f
        val right = 0.40f
        val top = -0.24f
        val bottom = 0.22f
        val segs = 10
        return Path().apply {
            for (i in 0..segs) {
                val p = project(left + (right - left) * i / segs, top, chroma)
                if (i == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y)
            }
            for (i in 1..segs) {
                val p = project(right, top + (bottom - top) * i / segs, chroma)
                lineTo(p.x, p.y)
            }
            for (i in 1..segs) {
                val p = project(right - (right - left) * i / segs, bottom, chroma)
                lineTo(p.x, p.y)
            }
            for (i in 1..segs) {
                val p = project(left, bottom - (bottom - top) * i / segs, chroma)
                lineTo(p.x, p.y)
            }
            close()
        }
    }

    if (chromaticAberration) {
        drawPath(
            path = buildPanelPath(1.014f),
            color = Color(0xFFE17B85).copy(alpha = 0.26f),
            style = Stroke(width = 1.4f),
        )
        drawPath(
            path = buildPanelPath(0.986f),
            color = Color(0xFF7EB3E6).copy(alpha = 0.26f),
            style = Stroke(width = 1.4f),
        )
    }

    val mainPath = buildPanelPath(1.0f)
    drawPath(path = mainPath, color = Color(0xFF334155).copy(alpha = 0.48f))
    drawPath(path = mainPath, color = Color(0xFFCBD5E1).copy(alpha = 0.72f), style = Stroke(width = 1.5f))

    val hStart = project(-0.30f, -0.12f, 1.0f)
    val hEnd = project(0.14f, -0.12f, 1.0f)
    drawLine(
        color = Color(0xFFE2E8F0).copy(alpha = 0.8f),
        start = hStart,
        end = hEnd,
        strokeWidth = 3f,
        cap = StrokeCap.Round,
    )
    val b1Start = project(-0.30f, 0.03f, 1.0f)
    val b1End = project(0.26f, 0.03f, 1.0f)
    drawLine(
        color = Color(0xFF94A3B8).copy(alpha = 0.55f),
        start = b1Start,
        end = b1End,
        strokeWidth = 2.2f,
        cap = StrokeCap.Round,
    )
}

private fun DrawScope.drawHandSkeleton(
    isRightHand: Boolean,
    gesture: PreviewHandGesture,
    project: (Float, Float) -> Offset,
) {
    val mirror = if (isRightHand) 1f else -1f
    val wrist = Offset(mirror * 0.28f, 0.62f)
    val palm = Offset(mirror * 0.24f, 0.44f)

    val fingerSpread = when (gesture) {
        PreviewHandGesture.OPEN_PALM -> 1.0f
        PreviewHandGesture.PINCH -> 0.55f
        PreviewHandGesture.GRAB -> 0.25f
    }

    val thumbTip = when (gesture) {
        PreviewHandGesture.PINCH -> Offset(mirror * 0.14f, 0.24f)
        PreviewHandGesture.GRAB -> Offset(mirror * 0.18f, 0.34f)
        PreviewHandGesture.OPEN_PALM -> Offset(mirror * 0.06f, 0.32f)
    }
    val indexTip = when (gesture) {
        PreviewHandGesture.PINCH -> Offset(mirror * 0.15f, 0.23f)
        PreviewHandGesture.GRAB -> Offset(mirror * 0.20f, 0.31f)
        PreviewHandGesture.OPEN_PALM -> Offset(mirror * 0.14f, 0.14f)
    }

    val fingerTips = listOf(
        thumbTip,
        indexTip,
        Offset(mirror * (0.22f + 0.02f * fingerSpread), 0.13f + (1f - fingerSpread) * 0.20f),
        Offset(mirror * (0.29f + 0.03f * fingerSpread), 0.17f + (1f - fingerSpread) * 0.18f),
        Offset(mirror * (0.35f + 0.04f * fingerSpread), 0.24f + (1f - fingerSpread) * 0.14f),
    )

    val wristPt = project(wrist.x, wrist.y)
    val palmPt = project(palm.x, palm.y)
    val boneColor = Color(0xFF72C39F).copy(alpha = 0.8f)
    val jointColor = Color(0xFFCDEEE0)

    drawLine(boneColor, wristPt, palmPt, strokeWidth = 2f, cap = StrokeCap.Round)
    drawCircle(jointColor, radius = 3f, center = wristPt)
    drawCircle(jointColor, radius = 3f, center = palmPt)

    fingerTips.forEachIndexed { idx, tip ->
        val mid = Offset((palm.x + tip.x) * 0.5f, (palm.y + tip.y) * 0.5f)
        val midPt = project(mid.x, mid.y)
        val tipPt = project(tip.x, tip.y)
        drawLine(boneColor, palmPt, midPt, strokeWidth = 1.8f, cap = StrokeCap.Round)
        drawLine(boneColor, midPt, tipPt, strokeWidth = 1.6f, cap = StrokeCap.Round)
        drawCircle(jointColor, radius = 2.4f, center = midPt)
        val isPinchPoint = gesture == PreviewHandGesture.PINCH && (idx == 0 || idx == 1)
        drawCircle(
            color = if (isPinchPoint) Color(0xFFE4B46A) else jointColor,
            radius = if (isPinchPoint) 3.8f else 2.5f,
            center = tipPt,
        )
    }

    if (gesture != PreviewHandGesture.GRAB) {
        val indexPt = project(indexTip.x, indexTip.y)
        val targetPt = project(0f, 0f)
        drawLine(
            color = if (gesture == PreviewHandGesture.PINCH) Color(0xFFE4B46A).copy(alpha = 0.7f)
            else Color(0xFF93C5FD).copy(alpha = 0.35f),
            start = indexPt,
            end = targetPt,
            strokeWidth = if (gesture == PreviewHandGesture.PINCH) 1.8f else 1.1f,
            cap = StrokeCap.Round,
        )
    }
}

private fun applyBarrelWarp(
    x: Float,
    y: Float,
    k1: Float,
    k2: Float,
    scale: Float = 1.0f,
): Offset {
    val r2 = x * x + y * y
    val denom = 1f + k1 * r2 + k2 * r2 * r2
    val factor = (1f / denom.coerceAtLeast(0.45f)) * (1f + k1 * 0.25f) * scale
    return Offset(x * factor, y * factor)
}

private fun buildCurvedAperturePath(
    cx: Float,
    cy: Float,
    rx: Float,
    ry: Float,
    k1: Float,
    k2: Float,
): Path {
    val curveFactor = ((k1 + k2 * 0.6f) * 1.4f).coerceIn(0.08f, 0.95f)
    val cornerRx = rx * (0.28f + curveFactor * 0.55f)
    val cornerRy = ry * (0.28f + curveFactor * 0.55f)
    val rect = Rect(cx - rx, cy - ry, cx + rx, cy + ry)
    return Path().apply {
        addRoundRect(
            RoundRect(
                rect = rect,
                cornerRadius = CornerRadius(cornerRx, cornerRy),
            )
        )
    }
}
