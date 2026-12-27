package com.sihoo.blendermcp

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.ZipFile

private const val MAX_APK = 128L * 1024 * 1024
private const val MAX_MANIFEST = 4L * 1024 * 1024

internal fun InputStream.copyBounded(out: java.io.OutputStream, max: Long): Long {
    val buf = ByteArray(65536)
    var total = 0L
    while (true) {
        val n = read(buf)
        if (n < 0) break
        total += n
        require(total <= max) { "Update exceeds size limit" }
        out.write(buf, 0, n)
    }
    return total
}

internal fun digest(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

@Suppress("DEPRECATION")
private fun checkPackage(context: Context, apk: File) {
    val pm = context.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val installed = pm.getPackageInfo(context.packageName, flags)
    val target = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: error("Invalid APK")
    require(target.packageName == installed.packageName) { "Wrong application" }
    val oldVersion = if (Build.VERSION.SDK_INT >= 28) installed.longVersionCode else installed.versionCode.toLong()
    val newVersion = if (Build.VERSION.SDK_INT >= 28) target.longVersionCode else target.versionCode.toLong()
    require(newVersion > oldVersion) { "Update must have a higher version" }
    val oldSigners = if (Build.VERSION.SDK_INT >= 28) installed.signingInfo?.apkContentsSigners else installed.signatures
    val newSigners = if (Build.VERSION.SDK_INT >= 28) target.signingInfo?.apkContentsSigners else target.signatures
    require(!oldSigners.isNullOrEmpty() && !newSigners.isNullOrEmpty() &&
        oldSigners.toSet() == newSigners.toSet()) { "APK signing key differs" }
}

internal fun restore(context: Context, open: () -> InputStream?): File {
    val base = File(context.applicationInfo.sourceDir)
    require(context.applicationInfo.splitSourceDirs.isNullOrEmpty()) { "Split APK is not supported" }
    val dir = File(context.cacheDir, "updates").apply { mkdirs() }
    val patch = File.createTempFile("patch-", ".zip", dir)
    val literal = File.createTempFile("literal-", ".bin", dir)
    val result = File.createTempFile("update-", ".apk", dir)
    var success = false
    try {
        open()?.use { input ->
            patch.outputStream().use { input.copyBounded(it, MAX_APK) }
        } ?: error("Cannot open patch")
        ZipFile(patch).use { zip ->
            val meta = zip.getEntry("manifest.json") ?: error("Missing manifest")
            val raw = java.io.ByteArrayOutputStream()
            zip.getInputStream(meta).use { it.copyBounded(raw, MAX_MANIFEST) }
            val m = JSONObject(raw.toString("UTF-8"))
            val format=m.getString("format")
            require(format=="apk-zip-delta-v1") { "Unsupported patch format" }
            require(digest(base) == m.getString("base_sha256")) { "Patch is for a different installed APK" }
            val size = m.getLong("target_size")
            require(size in 1..MAX_APK)
            val payload = zip.getEntry("literal.bin") ?: error("Missing patch data")
            zip.getInputStream(payload).use { input -> literal.outputStream().use { input.copyBounded(it, size) } }
            RandomAccessFile(base, "r").use { original ->
                RandomAccessFile(literal, "r").use { added ->
                    result.outputStream().buffered().use { out ->
                        val ops = m.getJSONArray("ops")
                        var total = 0L
                        val buffer = ByteArray(65536)
                        for (i in 0 until ops.length()) {
                            val op = ops.getJSONArray(i)
                            val from = when (op.getString(0)) {
                                "copy" -> original
                                "literal" -> added
                                else -> error("Invalid patch operation")
                            }
                            val offset = op.getLong(1)
                            var remaining = op.getLong(2)
                            require(offset >= 0 && remaining > 0 && offset <= from.length() &&
                                remaining <= from.length() - offset && remaining <= size - total)
                            total += remaining
                            from.seek(offset)
                            while (remaining > 0) {
                                val n = minOf(remaining, buffer.size.toLong()).toInt()
                                from.readFully(buffer, 0, n)
                                out.write(buffer, 0, n)
                                remaining -= n
                            }
                        }
                        require(total == size) { "Wrong restored size" }
                    }
                }
            }
            require(digest(result) == m.getString("target_sha256")) { "Restored APK hash mismatch" }
        }
        checkPackage(context, result)
        success = true
        return result
    } finally {
        patch.delete()
        literal.delete()
        if (!success) result.delete()
    }
}


private val checking=java.util.concurrent.atomic.AtomicBoolean()
internal fun MainActivity.checkDelta(){
    if(!checking.compareAndSet(false,true))return
    val dialog=android.app.AlertDialog.Builder(this).setTitle("델타 업데이트")
        .setMessage("설치 버전 확인 중").setCancelable(false).show()
    val app=applicationContext
    Thread {
        val result=runCatching {
            File(app.cacheDir,"updates").listFiles()?.filter {
                it.lastModified()<System.currentTimeMillis()-86400000L
            }?.forEach{it.delete()}
            downloadDelta(app){msg->runOnUiThread{if(dialog.isShowing)dialog.setMessage(msg)}}
        }
        runOnUiThread {
            checking.set(false)
            if(isDestroyed || isFinishing){result.getOrNull()?.delete();return@runOnUiThread}
            dialog.dismiss()
            result.onFailure { error ->
                val msg=if(error is java.io.IOException)"가상 사설망 연결을 확인한 뒤 다시 시도하십시오."
                    else error.message ?: "업데이트 검증 실패"
                android.app.AlertDialog.Builder(this).setMessage(msg).setPositiveButton("닫기",null).show()
            }.onSuccess { apk ->
                android.app.AlertDialog.Builder(this).setTitle("업데이트 준비 완료")
                    .setMessage("서명과 버전을 확인했습니다. 설치하면 앱이 종료됩니다. 변경 사항을 먼저 저장하십시오.")
                    .setNegativeButton("취소"){_,_->apk.delete()}
                    .setPositiveButton("설치"){_,_->
                        val uri=Uri.parse("content://$packageName.update/"+apk.name)
                        runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW)
                                .setDataAndType(uri,"application/vnd.android.package-archive")
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                        }.onFailure{android.widget.Toast.makeText(this,"설치 화면을 열 수 없습니다.",1).show()}
                    }.show()
            }
        }
    }.start()
}
