package com.sncamera.app

import android.app.Activity
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.IOException
import java.math.BigInteger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 사진/ZIP 저장 위치
 *  - 사진: 내장메모리/Pictures/SN_Camera/<S/N>/<S/N>_001.jpg  → 갤러리에 S/N 이름의 앨범으로 보임
 *  - ZIP : 내장메모리/Download/SN_Camera/<S/N>.zip
 */
object Store {
    const val ROOT = "SN_Camera"

    data class Photo(val uri: Uri, val name: String)

    fun cleanSn(s: String): String =
        s.trim().replace(Regex("[^A-Za-z0-9_-]+"), "-").trim('-')

    fun nextSerial(sn: String): String {
        val m = Regex("^(.*?)(\\d+)$").find(sn) ?: return sn
        val prefix = m.groupValues[1]
        val num = m.groupValues[2]
        return prefix + BigInteger(num).add(BigInteger.ONE).toString().padStart(num.length, '0')
    }

    private fun photoPath(sn: String) = "${Environment.DIRECTORY_PICTURES}/$ROOT/$sn/"
    private fun zipPath() = "${Environment.DIRECTORY_DOWNLOADS}/$ROOT/"

    /** 이 S/N 폴더에 있는 사진(이 앱이 저장한 것) 목록, 이름순 */
    fun photos(ctx: Context, sn: String): List<Photo> {
        val col = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val proj = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME)
        val out = mutableListOf<Photo>()
        ctx.contentResolver.query(
            col, proj,
            "${MediaStore.Images.Media.RELATIVE_PATH}=?", arrayOf(photoPath(sn)),
            "${MediaStore.Images.Media.DISPLAY_NAME} ASC"
        )?.use { c ->
            while (c.moveToNext()) {
                out += Photo(ContentUris.withAppendedId(col, c.getLong(0)), c.getString(1) ?: "")
            }
        }
        return out
    }

    /** 다음 사진 번호 (기존 사진 중 가장 큰 번호 + 1) */
    fun nextIndex(sn: String, photos: List<Photo>): Int {
        val re = Regex("^" + Regex.escape(sn) + "_(\\d+)\\.")
        val max = photos.mapNotNull { re.find(it.name)?.groupValues?.get(1)?.toIntOrNull() }.maxOrNull() ?: 0
        return max + 1
    }

    fun fileName(sn: String, idx: Int, ext: String) = "${sn}_${"%03d".format(idx)}.$ext"

    fun imageValues(sn: String, idx: Int, mime: String, ext: String) = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName(sn, idx, ext))
        put(MediaStore.MediaColumns.MIME_TYPE, mime)
        put(MediaStore.MediaColumns.RELATIVE_PATH, photoPath(sn))
    }

    /** 갤러리에서 고른 사진을 S/N 폴더로 복사 */
    fun copyIn(ctx: Context, src: Uri, sn: String, idx: Int): Uri? {
        val cr = ctx.contentResolver
        val mime = cr.getType(src) ?: "image/jpeg"
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.replace("jpeg", "jpg") ?: "jpg"
        val values = imageValues(sn, idx, mime, ext).apply { put(MediaStore.MediaColumns.IS_PENDING, 1) }
        val dst = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            cr.openInputStream(src)?.use { input ->
                cr.openOutputStream(dst)?.use { output -> input.copyTo(output) }
            }
            cr.update(dst, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            dst
        } catch (e: Exception) {
            cr.delete(dst, null, null)
            null
        }
    }

    /** S/N 폴더의 사진 전부를 Download/SN_Camera/<S/N>.zip 하나로 묶기 (기존 ZIP은 새로 덮어씀) */
    fun makeZip(ctx: Context, sn: String, start: Long, end: Long): Uri {
        val cr = ctx.contentResolver
        val list = photos(ctx, sn)
        val col = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        runCatching {
            cr.delete(
                col,
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf(zipPath(), "$sn.zip")
            )
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$sn.zip")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, zipPath())
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = cr.insert(col, values) ?: throw IOException("ZIP 파일을 만들 수 없어요")
        try {
            val os = cr.openOutputStream(uri) ?: throw IOException("ZIP 파일을 열 수 없어요")
            ZipOutputStream(BufferedOutputStream(os)).use { zip ->
                zip.setLevel(Deflater.BEST_SPEED)
                for (p in list) {
                    zip.putNextEntry(ZipEntry("$sn/${p.name}"))
                    cr.openInputStream(p.uri)?.use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA)
                val info = buildString {
                    appendLine("S/N: $sn")
                    appendLine("시작: ${fmt.format(Date(start))}")
                    appendLine("종료: ${fmt.format(Date(end))}")
                    appendLine("사진: ${list.size}장")
                    list.forEach { appendLine(" - ${it.name}") }
                }
                zip.putNextEntry(ZipEntry("$sn/info.txt"))
                zip.write(info.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            cr.delete(uri, null, null)
            throw e
        }
        return uri
    }

    /** S/N 사진과 ZIP 삭제 */
    fun deleteAll(ctx: Context, sn: String) {
        val cr = ctx.contentResolver
        runCatching {
            cr.delete(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                "${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(photoPath(sn))
            )
        }
        runCatching {
            cr.delete(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf(zipPath(), "$sn.zip")
            )
        }
    }

    fun shareZip(act: Activity, uri: Uri) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/zip")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        act.startActivity(Intent.createChooser(send, "ZIP 공유"))
    }

    fun openImage(act: Activity, uri: Uri) {
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "image/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { act.startActivity(view) }
    }
}

/** 촬영 기록 (앱 안에만 저장) */
data class Session(val sn: String, val start: Long, val end: Long, val count: Int)

object Sessions {
    private fun prefs(c: Context) = c.getSharedPreferences("sn_camera", Context.MODE_PRIVATE)

    fun all(c: Context): List<Session> {
        val arr = runCatching { JSONArray(prefs(c).getString("sessions", "[]")) }.getOrElse { JSONArray() }
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Session(o.getString("sn"), o.getLong("start"), o.getLong("end"), o.getInt("count"))
        }.sortedByDescending { it.end }
    }

    private fun write(c: Context, list: List<Session>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("sn", it.sn).put("start", it.start).put("end", it.end).put("count", it.count))
        }
        prefs(c).edit().putString("sessions", arr.toString()).apply()
    }

    fun save(c: Context, s: Session) = write(c, all(c).filter { it.sn != s.sn } + s)
    fun remove(c: Context, sn: String) = write(c, all(c).filter { it.sn != sn })

    fun active(c: Context): String? = prefs(c).getString("active", null)
    fun activeStart(c: Context): Long = prefs(c).getLong("active_start", System.currentTimeMillis())
    fun setActive(c: Context, sn: String) =
        prefs(c).edit().putString("active", sn).putLong("active_start", System.currentTimeMillis()).apply()
    fun clearActive(c: Context) = prefs(c).edit().remove("active").remove("active_start").apply()
}
