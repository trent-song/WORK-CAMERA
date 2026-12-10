package com.sncamera.app

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private lateinit var etSn: EditText
    private lateinit var list: LinearLayout
    private lateinit var btnPlus: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        etSn = findViewById(R.id.etSn)
        list = findViewById(R.id.list)
        btnPlus = findViewById(R.id.btnPlus)

        findViewById<Button>(R.id.btnToday).setOnClickListener {
            setSn(SimpleDateFormat("yyyyMMdd", Locale.US).format(Date()))
        }
        btnPlus.setOnClickListener {
            Sessions.all(this).firstOrNull()?.let { setSn(Store.nextSerial(it.sn)) }
        }
        findViewById<Button>(R.id.btnStart).setOnClickListener { start() }
        etSn.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_GO) { start(); true } else false
        }

        // 촬영 도중 앱이 꺼졌다면 그 S/N 촬영을 이어서 진행
        if (savedInstanceState == null) Sessions.active(this)?.let { openCamera(it) }
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun setSn(v: String) {
        etSn.setText(v)
        etSn.setSelection(v.length)
    }

    private fun start() {
        val sn = Store.cleanSn(etSn.text.toString())
        if (sn.isEmpty()) {
            etSn.error = "S/N을 입력하세요"
            return
        }
        Sessions.setActive(this, sn)
        openCamera(sn)
    }

    private fun openCamera(sn: String) {
        startActivity(Intent(this, CameraActivity::class.java).putExtra(CameraActivity.EXTRA_SN, sn))
    }

    private fun render() {
        val all = Sessions.all(this)
        btnPlus.visibility =
            if (all.firstOrNull()?.sn?.lastOrNull()?.isDigit() == true) View.VISIBLE else View.GONE
        list.removeAllViews()
        if (all.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "아직 촬영한 S/N이 없어요."
                setPadding(0, 32, 0, 32)
            })
            return
        }
        val fmt = SimpleDateFormat("M/d HH:mm", Locale.KOREA)
        for (s in all) {
            val row = LayoutInflater.from(this).inflate(R.layout.item_session, list, false)
            row.findViewById<TextView>(R.id.tvSn).text = s.sn
            row.findViewById<TextView>(R.id.tvInfo).text = "${fmt.format(Date(s.end))} · ${s.count}장"
            row.findViewById<Button>(R.id.btnShare).setOnClickListener { share(s) }
            row.findViewById<Button>(R.id.btnMore).setOnClickListener { more(s) }
            list.addView(row)
        }
    }

    private fun share(s: Session) {
        Toast.makeText(this, "ZIP 만드는 중…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val uri = withContext(Dispatchers.IO) {
                runCatching { Store.makeZip(this@MainActivity, s.sn, s.start, s.end) }.getOrNull()
            }
            if (uri != null) Store.shareZip(this@MainActivity, uri)
            else Toast.makeText(this@MainActivity, "ZIP을 만들지 못했어요", Toast.LENGTH_LONG).show()
        }
    }

    private fun more(s: Session) {
        val items = arrayOf("사진 보기", "이 S/N으로 이어서 촬영", "삭제")
        AlertDialog.Builder(this)
            .setTitle(s.sn)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> lifecycleScope.launch {
                        val first = withContext(Dispatchers.IO) { Store.photos(this@MainActivity, s.sn).firstOrNull() }
                        if (first != null) Store.openImage(this@MainActivity, first.uri)
                        else Toast.makeText(this@MainActivity, "사진이 없어요", Toast.LENGTH_SHORT).show()
                    }
                    1 -> { Sessions.setActive(this, s.sn); openCamera(s.sn) }
                    2 -> confirmDelete(s)
                }
            }
            .show()
    }

    private fun confirmDelete(s: Session) {
        AlertDialog.Builder(this)
            .setTitle("삭제")
            .setMessage("${s.sn}의 사진 ${s.count}장과 ZIP 파일을 휴대폰에서 지울까요?")
            .setPositiveButton("삭제") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { Store.deleteAll(this@MainActivity, s.sn) }
                    Sessions.remove(this@MainActivity, s.sn)
                    render()
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }
}
