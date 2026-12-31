package com.dnavarro.neospectro.renderer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import com.dnavarro.neospectro.utils.decodeSampledBitmapFromFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs

class GLES20Renderer(private val context: Context) : GLSurfaceView.Renderer {

    private val mSpectrumLogic = SpectrumLogic()
    private var mAudioViz: AudioViz? = null

    private val mPoints = FloatArray(SpectrumLogic.ARRAY_SIZE)
    private var mVertexBuffer: FloatBuffer

    // Matrices
    private val mMVPMatrix = FloatArray(16)
    private val mProjectionMatrix = FloatArray(16)
    private val mViewMatrix = FloatArray(16)

    // GL Handles
    private var mProgramHandle = 0
    private var mPositionHandle = 0
    private var mTexCoordHandle = 0
    private var mMVPMatrixHandle = 0
    private var mTextureUniformHandle = 0
    private var mTextureId = 0

    // Background Handles
    private var mBgProgramHandle = 0
    private var mBgPositionHandle = 0
    private var mBgTexCoordHandle = 0
    private var mBgTextureUniformHandle = 0
    private var mBgTextureId = 0
    private val mBgPoints = floatArrayOf(
        -1f, -1f, 0f, 1f,
        1f, -1f, 1f, 1f,
        -1f,  1f, 0f, 0f,
        1f,  1f, 1f, 0f
    )
    private val mBgVertexBuffer: FloatBuffer = ByteBuffer.allocateDirect(mBgPoints.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(mBgPoints).position(0) }

    // Glow Handles & Offscreen FBOs (0 = tight blur, 1 = temp, 2 = wide blur)
    private var mBlurProgramHandle = 0
    private var mBlurPositionHandle = 0
    private var mBlurTexCoordHandle = 0
    private var mBlurTextureUniformHandle = 0
    private var mBlurTexelOffsetUniformHandle = 0

    private var mGlowCompositeProgramHandle = 0
    private var mGlowCompositePositionHandle = 0
    private var mGlowCompositeTexCoordHandle = 0
    private var mGlowTightTextureUniformHandle = 0
    private var mGlowWideTextureUniformHandle = 0

    private val mGlowFboIds = IntArray(3)
    private val mGlowTexIds = IntArray(3)
    private var mGlowWidth = 0
    private var mGlowHeight = 0
    private var mGlowFboReady = false

    private val mQuadPoints = floatArrayOf(
        -1f, -1f, 0f, 0f,
        1f, -1f, 1f, 0f,
        -1f,  1f, 0f, 1f,
        1f,  1f, 1f, 1f
    )
    private val mQuadVertexBuffer: FloatBuffer = ByteBuffer.allocateDirect(mQuadPoints.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(mQuadPoints).position(0) }

    // Colors
    var mEdgeColor: Int = Color.rgb(3, 3, 255)
    var mMiddleColor: Int = Color.rgb(0, 128, 255)
    var mCenterColor: Int = Color.WHITE

    private var mWidth = 0
    private var mHeight = 0

    // State
    @Volatile
    private var mVisible = false
    @Volatile
    private var mAudioEnabled = false
    @Volatile
    private var mGlowEnabled = false
    private var mLastIsIdle = true

    init {
        val outlen = SpectrumLogic.NUM_LINES // 1024
        val half = outlen / 2

        for (i in 0 until outlen) {
            val idx = i * 8
            // Vertex 1
            mPoints[idx] = (i - half).toFloat()      // x
            mPoints[idx + 1] = 0f                    // y (updated later)
            mPoints[idx + 2] = 0f                    // s
            mPoints[idx + 3] = 0f                    // t

            // Vertex 2
            mPoints[idx + 4] = (i - half).toFloat()  // x
            mPoints[idx + 5] = 0f                    // y (updated later)
            mPoints[idx + 6] = 1f                    // s
            mPoints[idx + 7] = 0f                    // t
        }

        // Initialize Buffer
        mVertexBuffer = ByteBuffer.allocateDirect(mPoints.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        mVertexBuffer.put(mPoints).position(0)
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)

        // Get Density for SpectrumLogic logic
        val displayMetrics = context.resources.displayMetrics
        val density = displayMetrics.density
        mSpectrumLogic.density = density

        // Load Texture from Color
        val bitmap = generateGradientBitmap(mEdgeColor, mMiddleColor, mCenterColor)
        mTextureId = loadTexture(bitmap)

        // Reset offscreen glow FBO handles on new EGL context
        mGlowFboIds.fill(0)
        mGlowTexIds.fill(0)
        mGlowWidth = 0
        mGlowHeight = 0
        mGlowFboReady = false

        // Load Background Image & Glow preference
        mBgTextureId = 0
        val settingsRepository = com.dnavarro.neospectro.data.SettingsRepository.getInstance(context)
        mGlowEnabled = settingsRepository.isGlowEnabled()
        if (settingsRepository.hasBgImage()) {
            val file = settingsRepository.getBackgroundImageFile()
            if (file.exists()) {
                try {
                    val reqWidth = displayMetrics.widthPixels.coerceAtLeast(1080)
                    val reqHeight = displayMetrics.heightPixels.coerceAtLeast(1920)
                    val bgBitmap = decodeSampledBitmapFromFile(file, reqWidth, reqHeight)
                    if (bgBitmap != null) {
                        mBgTextureId = loadTexture(bgBitmap)
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }

        // Compile Shaders
        val vertexShader = loadShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER_CODE)
        val fragmentShader = loadShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER_CODE)

        mProgramHandle = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vertexShader)
            GLES20.glAttachShader(it, fragmentShader)
            GLES20.glLinkProgram(it)
        }

        mPositionHandle = GLES20.glGetAttribLocation(mProgramHandle, "a_Position")
        mTexCoordHandle = GLES20.glGetAttribLocation(mProgramHandle, "a_TexCoordinate")
        mMVPMatrixHandle = GLES20.glGetUniformLocation(mProgramHandle, "u_MVPMatrix")
        mTextureUniformHandle = GLES20.glGetUniformLocation(mProgramHandle, "u_Texture")

        // Compile Background Shaders
        val bgVertexShader = loadShader(GLES20.GL_VERTEX_SHADER, BG_VERTEX_SHADER_CODE)
        val bgFragmentShader = loadShader(GLES20.GL_FRAGMENT_SHADER, BG_FRAGMENT_SHADER_CODE)
        
        mBgProgramHandle = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, bgVertexShader)
            GLES20.glAttachShader(it, bgFragmentShader)
            GLES20.glLinkProgram(it)
        }
        mBgPositionHandle = GLES20.glGetAttribLocation(mBgProgramHandle, "a_Position")
        mBgTexCoordHandle = GLES20.glGetAttribLocation(mBgProgramHandle, "a_TexCoordinate")
        mBgTextureUniformHandle = GLES20.glGetUniformLocation(mBgProgramHandle, "u_Texture")

        // Compile Glow Blur & Composite Shaders
        val quadVertexShader = loadShader(GLES20.GL_VERTEX_SHADER, BG_VERTEX_SHADER_CODE)
        val blurFragmentShader = loadShader(GLES20.GL_FRAGMENT_SHADER, BLUR_FRAGMENT_SHADER_CODE)
        mBlurProgramHandle = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, quadVertexShader)
            GLES20.glAttachShader(it, blurFragmentShader)
            GLES20.glLinkProgram(it)
        }
        mBlurPositionHandle = GLES20.glGetAttribLocation(mBlurProgramHandle, "a_Position")
        mBlurTexCoordHandle = GLES20.glGetAttribLocation(mBlurProgramHandle, "a_TexCoordinate")
        mBlurTextureUniformHandle = GLES20.glGetUniformLocation(mBlurProgramHandle, "u_Texture")
        mBlurTexelOffsetUniformHandle = GLES20.glGetUniformLocation(mBlurProgramHandle, "u_TexelOffset")

        val glowCompositeFragmentShader =
            loadShader(GLES20.GL_FRAGMENT_SHADER, GLOW_COMPOSITE_FRAGMENT_SHADER_CODE)
        mGlowCompositeProgramHandle = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, quadVertexShader)
            GLES20.glAttachShader(it, glowCompositeFragmentShader)
            GLES20.glLinkProgram(it)
        }
        mGlowCompositePositionHandle = GLES20.glGetAttribLocation(mGlowCompositeProgramHandle, "a_Position")
        mGlowCompositeTexCoordHandle = GLES20.glGetAttribLocation(mGlowCompositeProgramHandle, "a_TexCoordinate")
        mGlowTightTextureUniformHandle = GLES20.glGetUniformLocation(mGlowCompositeProgramHandle, "u_TightTexture")
        mGlowWideTextureUniformHandle = GLES20.glGetUniformLocation(mGlowCompositeProgramHandle, "u_WideTexture")
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        mWidth = width
        mHeight = height
        GLES20.glViewport(0, 0, width, height)

        val halfW = width / 2f
        val halfH = height / 2f

        Matrix.orthoM(mProjectionMatrix, 0, -halfW, halfW, -halfH, halfH, -1f, 1f)

        // View Matrix - Scale content to fit screen width
        Matrix.setIdentityM(mViewMatrix, 0)
        val scaleX = width.toFloat() / SpectrumLogic.NUM_LINES
        Matrix.scaleM(mViewMatrix, 0, scaleX, 1f, 1f)

        // Calculate MVP
        Matrix.multiplyMM(mMVPMatrix, 0, mProjectionMatrix, 0, mViewMatrix, 0)
    }

    override fun onDrawFrame(gl: GL10?) {
        if (!mVisible) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            return
        }

        // Update Logic
        updateWaveLogic()

        // Update Buffer
        mVertexBuffer.position(0)
        mVertexBuffer.put(mPoints)
        mVertexBuffer.position(0)

        // Render offscreen dual-radius edge glow if enabled
        val useGlow = if (mGlowEnabled && mWidth > 0 && mHeight > 0) {
            ensureGlowFbos()
        } else {
            if (mGlowFboReady) releaseGlowFbos()
            false
        }

        if (useGlow) {
            GLES20.glViewport(0, 0, mGlowWidth, mGlowHeight)

            // Pass 1: Render wave into FBO 0
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mGlowFboIds[0])
            GLES20.glClearColor(0f, 0f, 0f, 0f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            drawWave()

            val invW = 1f / mGlowWidth
            val invH = 1f / mGlowHeight

            // Pass 2 & 3: Tight Gaussian blur -> FBO 0
            drawBlurPass(mGlowTexIds[0], mGlowFboIds[1], invW * 1.1f, 0f)
            drawBlurPass(mGlowTexIds[1], mGlowFboIds[0], 0f, invH * 1.1f)

            // Pass 4 & 5: Wide Gaussian blur -> FBO 2
            drawBlurPass(mGlowTexIds[0], mGlowFboIds[1], invW * 2.4f, 0f)
            drawBlurPass(mGlowTexIds[1], mGlowFboIds[2], 0f, invH * 2.4f)

            // Restore default framebuffer and full viewport
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, mWidth, mHeight)
        }

        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        // Draw Background
        if (mBgTextureId != 0) {
            GLES20.glUseProgram(mBgProgramHandle)

            mBgVertexBuffer.position(0)
            GLES20.glVertexAttribPointer(mBgPositionHandle, 2, GLES20.GL_FLOAT, false, 4 * 4, mBgVertexBuffer)
            GLES20.glEnableVertexAttribArray(mBgPositionHandle)

            // Texture Coords start at offset 2 floats (8 bytes)
            mBgVertexBuffer.position(2)
            GLES20.glVertexAttribPointer(mBgTexCoordHandle, 2, GLES20.GL_FLOAT, false, 4 * 4, mBgVertexBuffer)
            GLES20.glEnableVertexAttribArray(mBgTexCoordHandle)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mBgTextureId)
            GLES20.glUniform1i(mBgTextureUniformHandle, 1)

            // Draw Background Quad
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glDisableVertexAttribArray(mBgPositionHandle)
            GLES20.glDisableVertexAttribArray(mBgTexCoordHandle)
        }

        // Composite additive glow behind the crisp wave so glow radiates cleanly from its edges
        if (useGlow) {
            drawGlowComposite()
        }

        // Draw Foreground Wave
        drawWave()
    }

    private fun drawWave() {
        GLES20.glUseProgram(mProgramHandle)

        mVertexBuffer.position(0)
        GLES20.glVertexAttribPointer(mPositionHandle, 2, GLES20.GL_FLOAT, false, 4 * 4, mVertexBuffer)
        GLES20.glEnableVertexAttribArray(mPositionHandle)

        // Texture Coords start at offset 2 floats (8 bytes)
        mVertexBuffer.position(2)
        GLES20.glVertexAttribPointer(mTexCoordHandle, 2, GLES20.GL_FLOAT, false, 4 * 4, mVertexBuffer)
        GLES20.glEnableVertexAttribArray(mTexCoordHandle)

        GLES20.glUniformMatrix4fv(mMVPMatrixHandle, 1, false, mMVPMatrix, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mTextureId)
        GLES20.glUniform1i(mTextureUniformHandle, 0)

        // Draw Triangle Strip
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, mPoints.size / 4)

        GLES20.glDisableVertexAttribArray(mPositionHandle)
        GLES20.glDisableVertexAttribArray(mTexCoordHandle)
    }

    private fun drawBlurPass(sourceTexId: Int, targetFboId: Int, offsetX: Float, offsetY: Float) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, targetFboId)
        GLES20.glUseProgram(mBlurProgramHandle)

        mQuadVertexBuffer.position(0)
        GLES20.glVertexAttribPointer(mBlurPositionHandle, 2, GLES20.GL_FLOAT, false, 4 * 4, mQuadVertexBuffer)
        GLES20.glEnableVertexAttribArray(mBlurPositionHandle)

        mQuadVertexBuffer.position(2)
        GLES20.glVertexAttribPointer(mBlurTexCoordHandle, 2, GLES20.GL_FLOAT, false, 4 * 4, mQuadVertexBuffer)
        GLES20.glEnableVertexAttribArray(mBlurTexCoordHandle)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sourceTexId)
        GLES20.glUniform1i(mBlurTextureUniformHandle, 0)
        GLES20.glUniform2f(mBlurTexelOffsetUniformHandle, offsetX, offsetY)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(mBlurPositionHandle)
        GLES20.glDisableVertexAttribArray(mBlurTexCoordHandle)
    }

    private fun drawGlowComposite() {
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE)

        GLES20.glUseProgram(mGlowCompositeProgramHandle)

        mQuadVertexBuffer.position(0)
        GLES20.glVertexAttribPointer(mGlowCompositePositionHandle, 2, GLES20.GL_FLOAT, false, 4 * 4, mQuadVertexBuffer)
        GLES20.glEnableVertexAttribArray(mGlowCompositePositionHandle)

        mQuadVertexBuffer.position(2)
        GLES20.glVertexAttribPointer(mGlowCompositeTexCoordHandle, 2, GLES20.GL_FLOAT, false, 4 * 4, mQuadVertexBuffer)
        GLES20.glEnableVertexAttribArray(mGlowCompositeTexCoordHandle)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mGlowTexIds[0])
        GLES20.glUniform1i(mGlowTightTextureUniformHandle, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mGlowTexIds[2])
        GLES20.glUniform1i(mGlowWideTextureUniformHandle, 1)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(mGlowCompositePositionHandle)
        GLES20.glDisableVertexAttribArray(mGlowCompositeTexCoordHandle)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun ensureGlowFbos(): Boolean {
        val targetW = (mWidth / 4).coerceAtLeast(1)
        val targetH = (mHeight / 4).coerceAtLeast(1)
        if (mGlowFboReady && mGlowWidth == targetW && mGlowHeight == targetH) {
            return true
        }

        releaseGlowFbos()

        GLES20.glGenFramebuffers(3, mGlowFboIds, 0)
        GLES20.glGenTextures(3, mGlowTexIds, 0)

        for (i in 0 until 3) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mGlowTexIds[i])
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                GLES20.GL_RGBA,
                targetW,
                targetH,
                0,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                null
            )
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mGlowFboIds[i])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER,
                GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D,
                mGlowTexIds[i],
                0
            )
            if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                releaseGlowFbos()
                return false
            }
        }

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        mGlowWidth = targetW
        mGlowHeight = targetH
        mGlowFboReady = true
        return true
    }

    private fun releaseGlowFbos() {
        if (mGlowFboIds[0] != 0) {
            GLES20.glDeleteFramebuffers(3, mGlowFboIds, 0)
            mGlowFboIds.fill(0)
        }
        if (mGlowTexIds[0] != 0) {
            GLES20.glDeleteTextures(3, mGlowTexIds, 0)
            mGlowTexIds.fill(0)
        }
        mGlowWidth = 0
        mGlowHeight = 0
        mGlowFboReady = false
    }

    private fun updateWaveLogic() {
        var data: IntArray? = null
        var len = 0

        if (mAudioEnabled && mAudioViz != null) {
            data = mAudioViz!!.getFormattedData(1, 1)
            len = data.size
        }


        var isIdle = true
        if (len > 0) {
             isIdle = false
        }

        if (isIdle && !mLastIsIdle) {
            mSpectrumLogic.reset()
        }
        mLastIsIdle = isIdle

        if (isIdle) {
            mSpectrumLogic.updateIdle(mPoints)
        } else {
            // Always treat width as full lines for logic updates, scaling handles visual fit
            mSpectrumLogic.updateAudio(data!!, mPoints, SpectrumLogic.NUM_LINES, len)
        }
    }

    fun setVisible(visible: Boolean) {
        mVisible = visible
        if (visible) {
            mSpectrumLogic.reset()
            if (mAudioEnabled) startAudio()
        } else {
            stopAudio()
        }
    }

    fun setAudioEnabled(enabled: Boolean) {
        val wasEnabled = mAudioEnabled
        mAudioEnabled = enabled
        if (enabled && !wasEnabled && mVisible) {
            startAudio()
        } else if (!enabled && wasEnabled) {
            stopAudio()
        }
    }

    fun setGlowEnabled(enabled: Boolean) {
        mGlowEnabled = enabled
    }

    private fun startAudio() {
        if (mAudioViz == null) {
            mAudioViz = AudioViz(AudioViz.TYPE_FFT, 512)
        }
        mAudioViz?.start()
    }

    private fun stopAudio() {
        mAudioViz?.stop()
        mAudioViz?.release()
        mAudioViz = null
    }

    fun updateTextureColor(edgeColor: Int, middleColor: Int, centerColor: Int) {
        if (edgeColor == mEdgeColor && middleColor == mMiddleColor && centerColor == mCenterColor && mTextureId != 0) {
            return
        }
        mEdgeColor = edgeColor
        mMiddleColor = middleColor
        mCenterColor = centerColor
        if (mTextureId != 0) {
            val textures = IntArray(1)
            textures[0] = mTextureId
            GLES20.glDeleteTextures(1, textures, 0)
        }
        val bitmap = generateGradientBitmap(edgeColor, middleColor, centerColor)
        mTextureId = loadTexture(bitmap)
    }

    fun setBackgroundImage(bitmap: Bitmap?) {
        if (mBgTextureId != 0) {
            val textures = IntArray(1)
            textures[0] = mBgTextureId
            GLES20.glDeleteTextures(1, textures, 0)
            mBgTextureId = 0
        }
        if (bitmap != null) {
            mBgTextureId = loadTexture(bitmap)
        }
    }

    private fun generateGradientBitmap(edgeColor: Int, middleColor: Int, centerColor: Int): Bitmap {
        val width = 64
        val height = 1
        val bitmap = createBitmap(width, height)

        val edgeR = Color.red(edgeColor)
        val edgeG = Color.green(edgeColor)
        val edgeB = Color.blue(edgeColor)

        val middleR = Color.red(middleColor)
        val middleG = Color.green(middleColor)
        val middleB = Color.blue(middleColor)

        val centerR = Color.red(centerColor)
        val centerG = Color.green(centerColor)
        val centerB = Color.blue(centerColor)

        for (i in 0 until width) {
            // Distance from center (0 to 1)
            // Center is 31.5. Edge 0 is 31.5 away. Edge 63 is 31.5 away.
            val distanceToCenter = abs(i - 31.5f) / 31.5f

            val r: Int
            val g: Int
            val b: Int

            if (distanceToCenter < 0.5f) {
                // Interpolate between Center and Middle
                val t = distanceToCenter * 2
                r = (centerR + (middleR - centerR) * t).toInt()
                g = (centerG + (middleG - centerG) * t).toInt()
                b = (centerB + (middleB - centerB) * t).toInt()
            } else {
                // Interpolate between Middle and Edge
                val t = (distanceToCenter - 0.5f) * 2
                r = (middleR + (edgeR - middleR) * t).toInt()
                g = (middleG + (edgeG - middleG) * t).toInt()
                b = (middleB + (edgeB - middleB) * t).toInt()
            }

            bitmap[i, 0] = Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
        }
        return bitmap
    }

    private fun loadShader(type: Int, shaderCode: String): Int {
        return GLES20.glCreateShader(type).also { shader ->
            GLES20.glShaderSource(shader, shaderCode)
            GLES20.glCompileShader(shader)
        }
    }

    private fun loadTexture(bitmap: Bitmap): Int {
        val textureHandle = IntArray(1)
        GLES20.glGenTextures(1, textureHandle, 0)

        if (textureHandle[0] != 0) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureHandle[0])

            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_REPEAT)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_REPEAT)

            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)

            bitmap.recycle()
        }

        return textureHandle[0]
    }

    companion object {

        private const val VERTEX_SHADER_CODE = """
            uniform mat4 u_MVPMatrix;
            attribute vec4 a_Position;
            attribute vec2 a_TexCoordinate;
            varying vec2 v_TexCoordinate;
            
            void main() {
                v_TexCoordinate = a_TexCoordinate;
                gl_Position = u_MVPMatrix * a_Position;
            }
        """

        // Simple texture sampling
        private const val FRAGMENT_SHADER_CODE = """
            precision mediump float;
            uniform sampler2D u_Texture;
            varying vec2 v_TexCoordinate;
            
            void main() {
                gl_FragColor = texture2D(u_Texture, v_TexCoordinate);
            }
        """

        private const val BG_VERTEX_SHADER_CODE = """
            attribute vec4 a_Position;
            attribute vec2 a_TexCoordinate;
            varying vec2 v_TexCoordinate;
            
            void main() {
                v_TexCoordinate = a_TexCoordinate;
                gl_Position = a_Position;
            }
        """

        private const val BG_FRAGMENT_SHADER_CODE = """
            precision mediump float;
            uniform sampler2D u_Texture;
            varying vec2 v_TexCoordinate;
            
            void main() {
                gl_FragColor = texture2D(u_Texture, v_TexCoordinate);
            }
        """

        // 9-tap separable Gaussian blur using 5 hardware bilinear taps
        private const val BLUR_FRAGMENT_SHADER_CODE = """
            precision mediump float;
            uniform sampler2D u_Texture;
            uniform vec2 u_TexelOffset;
            varying vec2 v_TexCoordinate;

            void main() {
                vec4 sum = texture2D(u_Texture, v_TexCoordinate) * 0.2270270270;
                sum += texture2D(u_Texture, v_TexCoordinate + u_TexelOffset * 1.3846153846) * 0.3162162162;
                sum += texture2D(u_Texture, v_TexCoordinate - u_TexelOffset * 1.3846153846) * 0.3162162162;
                sum += texture2D(u_Texture, v_TexCoordinate + u_TexelOffset * 3.2307692308) * 0.0702702703;
                sum += texture2D(u_Texture, v_TexCoordinate - u_TexelOffset * 3.2307692308) * 0.0702702703;
                gl_FragColor = sum;
            }
        """

        private const val GLOW_COMPOSITE_FRAGMENT_SHADER_CODE = """
            precision mediump float;
            uniform sampler2D u_TightTexture;
            uniform sampler2D u_WideTexture;
            varying vec2 v_TexCoordinate;

            void main() {
                vec3 tight = texture2D(u_TightTexture, v_TexCoordinate).rgb;
                vec3 wide = texture2D(u_WideTexture, v_TexCoordinate).rgb;
                vec3 glow = tight * 0.75 + wide * 1.05;
                gl_FragColor = vec4(glow, 0.0);
            }
        """

    }
}
