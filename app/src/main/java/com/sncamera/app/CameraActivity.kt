package com.sncamera.app

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CameraActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_SN = "sn"
    }

    private lateinit var sn: String
    private lateinit var preview: PreviewView
    private lateinit var tvCount: TextView
    private lateinit var ivLast: ImageView
    private lateinit var btnFlash: TextView
    private lateinit var flashView: View

    private var imageCapture: ImageCapture? = null
    private var nextIdx = 1
    private var count = 0
    private var lastUri: Uri? = null
    private var ending = false

    private val flashModes = intArrayOf(ImageCapture.FLASH_MODE_OFF, ImageCapture.FLASH_MODE_AUTO, ImageCapture.FLASH_MODE_ON)
    private val flashLabels = arrayOf("플래시 끔", "플래시 자동", "플래시 켬")
    private var flashI = 0

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera()
        else Toast.makeText(this, "카메라 권한이 필요해요. 설정에서 허용해 주세요.", Toast.LENGTH_LONG).show()
    }

    private val pickPhotos = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris ->
        if (uris.isNotEmpty()) importPhotos(uris)
    }

    // 화면은 세로 고정이지만, 폰을 눕혀 찍으면 사진도 가로로 저장되도록
    private val orientation by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == OrientationEventListener.ORIENTATION_UNKNOWN) return
                imageCapture?.targetRotation = when (o) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val s = intent.getStringExtra(EXTRA_SN) ?: Sessions.active(this)
        if (s == null) { finish(); return }
        sn = s
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_camera)

        preview = findViewById(R.id.preview)
        tvCount = findViewById(R.id.tvCount)
        ivLast = findViewById(R.id.ivLast)
        btnFlash = findViewById(R.id.btnFlash)
        flashView = findViewById(R.id.flash)
        ivLast.clipToOutline = true
        findViewById<TextView>(R.id.tvSn).text = "S/N $sn"

        findViewById<View>(R.id.shutter).setOnClickListener { capture() }
        findViewById<View>(R.id.btnGallery).setOnClickListener {
            pickPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        findViewById<View>(R.id.btnEnd).setOnClickListener { confirmEnd() }
        ivLast.setOnClickListener { lastUri?.let { Store.openImage(this, it) } }
        btnFlash.setOnClickListener {
            flashI = (flashI + 1) % flashModes.size
            btnFlash.text = flashLabels[flashI]
            imageCapture?.flashMode = flashModes[flashI]
        }
        onBackPressedDispatcher.addCallback(this) { confirmEnd() }

        refresh()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            askCamera.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onStart() {
        super.onStart()
        if (orientation.canDetectOrientation()) orientation.enable()
    }

    override fun onStop() {
        super.onStop()
        orientation.disable()
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val pv = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val ic = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setFlashMode(flashModes[flashI])
                .build()
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, ic)
                imageCapture = ic
            } catch (e: Exception) {
                Toast.makeText(this, "카메라를 열 수 없어요: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** 이 S/N 폴더의 사진 수, 다음 번호, 마지막 썸네일 다시 읽기 */
    private fun refresh() {
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) { Store.photos(this@CameraActivity, sn) }
            count = list.size
            nextIdx = maxOf(nextIdx, Store.nextIndex(sn, list))
            updateCount()
            list.lastOrNull()?.let { showThumb(it.uri) }
        }
    }

    private fun updateCount() {
        tvCount.text = "${count}장"
    }

    private fun capture() {
        val ic = imageCapture ?: return
        if (ending) return
        val idx = nextIdx++
        val opts = ImageCapture.OutputFileOptions.Builder(
            contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            Store.imageValues(sn, idx, "image/jpeg", "jpg")
        ).build()

        flashView.alpha = 0.7f
        flashView.animate().alpha(0f).setDuration(160).start()

        ic.takePicture(opts, ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                count++
                updateCount()
                result.savedUri?.let { showThumb(it) }
            }

            override fun onError(e: ImageCaptureException) {
                Toast.makeText(this@CameraActivity, "촬영 실패: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        })
    }

    private fun showThumb(uri: Uri) {
        lastUri = uri
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                runCatching { contentResolver.loadThumbnail(uri, Size(240, 240), null) }.getOrNull()
            }
            if (bmp != null) ivLast.setImageBitmap(bmp)
        }
    }

    private fun importPhotos(uris: List<Uri>) {
        val first = nextIdx
        nextIdx += uris.size
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                uris.mapIndexedNotNull { i, u -> Store.copyIn(this@CameraActivity, u, sn, first + i) }.size
            }
            Toast.makeText(this@CameraActivity, "갤러리에서 ${ok}장 추가", Toast.LENGTH_SHORT).show()
            refresh()
        }
    }

    // 볼륨 버튼으로도 촬영
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.repeatCount == 0) capture()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun confirmEnd() {
        if (ending) return
        if (count == 0) {
            AlertDialog.Builder(this)
                .setTitle("촬영 종료")
                .setMessage("찍은 사진이 없어요. 이 S/N 촬영을 취소할까요?")
                .setPositiveButton("취소하고 나가기") { _, _ ->
                    Sessions.clearActive(this)
                    finish()
                }
                .setNegativeButton("계속 촬영", null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("촬영 종료")
            .setMessage("S/N $sn · ${count}장\n찍은 사진을 하나의 ZIP 파일로 묶어 저장할까요?")
            .setPositiveButton("종료·저장") { _, _ -> finishSession() }
            .setNegativeButton("계속 촬영", null)
            .show()
    }

    private fun finishSession() {
        ending = true
        val progress = AlertDialog.Builder(this)
            .setTitle("저장 중")
            .setView(ProgressBar(this).apply { setPadding(0, 40, 0, 40) })
            .setCancelable(false)
            .show()
        val start = Sessions.activeStart(this)
        lifecycleScope.launch {
            val end = System.currentTimeMillis()
            val result = withContext(Dispatchers.IO) {
                runCatching { Store.makeZip(this@CameraActivity, sn, start, end) }
            }
            val total = withContext(Dispatchers.IO) { Store.photos(this@CameraActivity, sn).size }
            Sessions.save(this@CameraActivity, Session(sn, start, end, total))
            Sessions.clearActive(this@CameraActivity)
            progress.dismiss()

            val zip = result.getOrNull()
            val msg = if (zip != null)
                "사진 ${total}장\n\n갤러리: 사진/${Store.ROOT}/$sn 앨범\nZIP: 다운로드/${Store.ROOT}/$sn.zip"
            else
                "사진 ${total}장은 갤러리의 ${Store.ROOT}/$sn 앨범에 저장됐지만 ZIP을 만들지 못했어요.\n목록에서 ‘ZIP 공유’로 다시 만들 수 있어요."
            val dlg = AlertDialog.Builder(this@CameraActivity)
                .setTitle(if (zip != null) "저장 완료" else "일부 저장")
                .setMessage(msg)
                .setCancelable(false)
                .setPositiveButton("확인") { _, _ -> finish() }
            if (zip != null) dlg.setNeutralButton("ZIP 공유") { _, _ ->
                Store.shareZip(this@CameraActivity, zip)
                finish()
            }
            dlg.show()
        }
    }
}
