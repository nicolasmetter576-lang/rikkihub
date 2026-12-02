package me.rerere.rikkihub.ui.hooks

import android.graphics.Matrix
import android.graphics.Path as AndroidPath
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.clipPath
import kotlin.math.roundToInt

@Composable
fun rememberAvatarRotation(loading: Boolean): State<Float>? {
    if (!loading) return null
    val infiniteTransition = rememberInfiniteTransition(label = "AvatarSpin")
    return infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = 3000,
                easing = LinearEasing,
            ),
        ),
        label = "AvatarSpinAngle",
    )
}

@Composable
fun Modifier.avatarOutlineClip(rotationState: State<Float>?): Modifier {
    if (rotationState == null) return this.clip(CircleShape)
    val cookieShape = MaterialShapes.Cookie6Sided.toShape(0)
    return this.drawWithCache {
        val baseAndroidPath = AndroidPath()
        when (val outline = cookieShape.createOutline(size, layoutDirection, this)) {
            is Outline.Generic -> baseAndroidPath.set(outline.path.asAndroidPath())
            is Outline.Rounded -> {
                val composePath = Path().apply { addRoundRect(outline.roundRect) }
                baseAndroidPath.set(composePath.asAndroidPath())
            }
            is Outline.Rectangle -> {
                baseAndroidPath.addRect(
                    outline.rect.left,
                    outline.rect.top,
                    outline.rect.right,
                    outline.rect.bottom,
                    AndroidPath.Direction.CW,
                )
            }
        }
        val rotatedAndroidPath = AndroidPath()
        val rotatedComposePath = rotatedAndroidPath.asComposePath()
        val matrix = Matrix()
        onDrawWithContent {
            if (size.width <= 0f || size.height <= 0f) return@onDrawWithContent
            matrix.setRotate(rotationState.value, size.width / 2f, size.height / 2f)
            rotatedAndroidPath.set(baseAndroidPath)
            rotatedAndroidPath.transform(matrix)
            clipPath(rotatedComposePath) {
                this@onDrawWithContent.drawContent()
            }
        }
    }
}

@Composable
fun rememberAvatarShape(loading: Boolean): Shape {
    val rotation = rememberAvatarRotation(loading) ?: return CircleShape
    return MaterialShapes.Cookie6Sided.toShape(rotation.value.roundToInt())
}
