package com.example.iconpalettestudio

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.DocumentsContract
import android.util.Base64
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    private data class PendingIcon(
        val fileName: String,
        val bytes: ByteArray
    )

    private var pendingFolderIcons: List<PendingIcon> = emptyList()
    private var pendingFolderName: String = "IconPaletteStudio_Icons"
    private var pendingPackZipAfterFolder: Boolean = false

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null

        if (result.resultCode != Activity.RESULT_OK) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }

        val data = result.data
        val clipData = data?.clipData
        if (clipData != null && clipData.itemCount > 0) {
            val uris = Array(clipData.itemCount) { idx -> clipData.getItemAt(idx).uri }
            callback.onReceiveValue(uris)
        } else {
            val singleUri = data?.data
            if (singleUri != null) {
                callback.onReceiveValue(arrayOf(singleUri))
            } else {
                callback.onReceiveValue(null)
            }
        }
    }

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        val iconsToWrite = pendingFolderIcons
        val desiredFolderName = pendingFolderName
        val alsoPackZip = pendingPackZipAfterFolder
        pendingFolderIcons = emptyList()
        pendingPackZipAfterFolder = false

        if (treeUri == null) {
            notifyJsFolderResult(
                ok = false,
                folderLabel = "",
                savedCount = 0,
                zipName = "",
                message = "Выбор папки отменён"
            )
            return@registerForActivityResult
        }

        if (iconsToWrite.isEmpty()) {
            notifyJsFolderResult(
                ok = false,
                folderLabel = "",
                savedCount = 0,
                zipName = "",
                message = "Нет иконок для сохранения"
            )
            return@registerForActivityResult
        }

        try {
            val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            contentResolver.takePersistableUriPermission(treeUri, takeFlags)
        } catch (_: SecurityException) {
            // Некоторые провайдеры не поддерживают persistable URI — временные права уже выданы
        }

        Thread {
            writeIconsToPickedFolder(treeUri, desiredFolderName, iconsToWrite, alsoPackZip)
        }.start()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        progressBar = findViewById(R.id.progressBar)

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = true
        settings.allowContentAccess = true
        @Suppress("DEPRECATION")
        settings.allowFileAccessFromFileURLs = true
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("file://") || url.startsWith("data:") || url.startsWith("blob:")) {
                    return false
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    progressBar.visibility = View.VISIBLE
                    progressBar.progress = newProgress
                } else {
                    progressBar.visibility = View.GONE
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    putExtra(
                        Intent.EXTRA_MIME_TYPES,
                        arrayOf("image/*", "application/zip", "application/octet-stream", "*/*")
                    )
                }

                return try {
                    fileChooserLauncher.launch(Intent.createChooser(intent, "Выберите иконки, ZIP или MTZ"))
                    true
                } catch (_: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                return super.onConsoleMessage(consoleMessage)
            }
        }

        webView.setDownloadListener(DownloadListener { url, _, _, mimeType, _ ->
            if (url.startsWith("data:")) {
                val commaIdx = url.indexOf(",")
                if (commaIdx != -1) {
                    val header = url.substring(5, commaIdx)
                    val base64Data = url.substring(commaIdx + 1)
                    val isBase64 = header.contains(";base64")
                    val resolvedMime = header.substringBefore(";").ifEmpty { mimeType ?: "application/octet-stream" }
                    val ext = when {
                        resolvedMime.contains("zip") -> "zip"
                        resolvedMime.contains("png") -> "png"
                        else -> "bin"
                    }
                    val bytes = if (isBase64) {
                        Base64.decode(base64Data, Base64.DEFAULT)
                    } else {
                        Uri.decode(base64Data).toByteArray(Charsets.UTF_8)
                    }
                    saveBytesToDownloads("recolored_export.$ext", resolvedMime, bytes, shareAfter = true)
                }
            }
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    finish()
                }
            }
        })

        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun sanitizeFolderName(raw: String?): String {
        val cleaned = (raw ?: "")
            .replace(Regex("[\\/:*?\"<>|]"), "_")
            .trim()
            .trim('.')
        if (cleaned.isNotEmpty()) return cleaned
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return "IconPaletteStudio_$stamp"
    }

    private fun sanitizeFileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\/:*?\"<>|]"), "_")
            .trim()
        val safeBase = if (base.isEmpty()) "icon.png" else base
        return if (safeBase.lowercase(Locale.ROOT).endsWith(".png")) safeBase else "$safeBase.png"
    }

    private fun launchFolderPicker(icons: List<PendingIcon>, folderName: String, alsoPackZip: Boolean) {
        if (icons.isEmpty()) {
            runOnUiThread {
                Toast.makeText(this, "Нет иконок для установки в папку", Toast.LENGTH_SHORT).show()
            }
            return
        }
        pendingFolderIcons = icons
        pendingFolderName = sanitizeFolderName(folderName)
        pendingPackZipAfterFolder = alsoPackZip

        runOnUiThread {
            try {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        val initialUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues())?.also {
                                try {
                                    contentResolver.delete(it, null, null)
                                } catch (_: Exception) {
                                }
                            }
                        } else {
                            null
                        }
                        if (initialUri != null) {
                            putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri)
                        }
                    }
                }
                folderPickerLauncher.launch(intent)
            } catch (e: Exception) {
                pendingFolderIcons = emptyList()
                pendingPackZipAfterFolder = false
                Toast.makeText(this, "Не удалось открыть выбор папки: ${e.message}", Toast.LENGTH_LONG).show()
                notifyJsFolderResult(
                    ok = false,
                    folderLabel = "",
                    savedCount = 0,
                    zipName = "",
                    message = "Ошибка открытия выбора папки: ${e.message}"
                )
            }
        }
    }

    private fun writeIconsToPickedFolder(
        treeUri: Uri,
        folderName: String,
        icons: List<PendingIcon>,
        alsoPackZip: Boolean
    ) {
        try {
            val rootDoc = DocumentFile.fromTreeUri(this, treeUri)
            if (rootDoc == null || !rootDoc.canWrite()) {
                runOnUiThread {
                    Toast.makeText(this, "Нет прав на запись в выбранную папку", Toast.LENGTH_LONG).show()
                }
                notifyJsFolderResult(
                    ok = false,
                    folderLabel = "",
                    savedCount = 0,
                    zipName = "",
                    message = "Нет прав на запись в выбранную папку"
                )
                return
            }

            // Переиспользуем существующую подпапку с таким же именем, чтобы обновлять её аккуратно без дублей (1), (2)
            val existingSubdir = rootDoc.findFile(folderName)
            val targetDir = when {
                existingSubdir != null && existingSubdir.isDirectory -> existingSubdir
                else -> rootDoc.createDirectory(folderName)
            }

            if (targetDir == null || !targetDir.canWrite()) {
                runOnUiThread {
                    Toast.makeText(this, "Не удалось создать папку «$folderName»", Toast.LENGTH_LONG).show()
                }
                notifyJsFolderResult(
                    ok = false,
                    folderLabel = "",
                    savedCount = 0,
                    zipName = "",
                    message = "Не удалось создать папку «$folderName»"
                )
                return
            }

            var savedCount = 0
            for (icon in icons) {
                val cleanName = sanitizeFileName(icon.fileName)
                val existingFile = targetDir.findFile(cleanName)
                if (existingFile != null && existingFile.exists()) {
                    try {
                        existingFile.delete()
                    } catch (_: Exception) {
                    }
                }
                val outFile = targetDir.createFile("image/png", cleanName) ?: continue
                contentResolver.openOutputStream(outFile.uri, "wt")?.use { out ->
                    out.write(icon.bytes)
                    out.flush()
                    savedCount++
                }
            }

            val folderLabel = "${rootDoc.name ?: "Папка"}/$folderName"
            var zipName = ""

            if (alsoPackZip && savedCount > 0) {
                val zipBytes = buildZipBytes(icons)
                zipName = "$folderName.zip"
                val existingZip = targetDir.findFile(zipName)
                if (existingZip != null && existingZip.exists()) {
                    try {
                        existingZip.delete()
                    } catch (_: Exception) {
                    }
                }
                val zipDoc = targetDir.createFile("application/zip", zipName)
                if (zipDoc != null) {
                    contentResolver.openOutputStream(zipDoc.uri, "wt")?.use { out ->
                        out.write(zipBytes)
                        out.flush()
                    }
                }
            }

            runOnUiThread {
                val msg = if (zipName.isNotEmpty()) {
                    "Установлено иконок: $savedCount в «$folderLabel» + архив $zipName"
                } else {
                    "Установлено иконок: $savedCount в папку «$folderLabel»"
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                notifyJsFolderResult(
                    ok = savedCount > 0,
                    folderLabel = folderLabel,
                    savedCount = savedCount,
                    zipName = zipName,
                    message = msg
                )
            }
        } catch (e: Exception) {
            runOnUiThread {
                Toast.makeText(this, "Ошибка установки в папку: ${e.message}", Toast.LENGTH_LONG).show()
            }
            notifyJsFolderResult(
                ok = false,
                folderLabel = "",
                savedCount = 0,
                zipName = "",
                message = "Ошибка установки в папку: ${e.message}"
            )
        }
    }

    private fun buildZipBytes(icons: List<PendingIcon>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            val usedNames = HashSet<String>()
            for (icon in icons) {
                var entryName = sanitizeFileName(icon.fileName)
                var counter = 1
                while (!usedNames.add(entryName)) {
                    val stem = entryName.removeSuffix(".png")
                    entryName = "${stem}_$counter.png"
                    counter++
                }
                zos.putNextEntry(ZipEntry(entryName))
                zos.write(icon.bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun notifyJsFolderResult(
        ok: Boolean,
        folderLabel: String,
        savedCount: Int,
        zipName: String,
        message: String
    ) {
        val payload = JSONObject().apply {
            put("ok", ok)
            put("folderLabel", folderLabel)
            put("savedCount", savedCount)
            put("zipName", zipName)
            put("message", message)
        }.toString()

        val quoted = JSONObject.quote(payload)
        runOnUiThread {
            webView.evaluateJavascript(
                "window.onAndroidFolderInstallResult && window.onAndroidFolderInstallResult($quoted);",
                null
            )
        }
    }

    private fun saveBytesToDownloads(
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        shareAfter: Boolean
    ): File? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/IconPaletteStudio")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    contentResolver.update(uri, values, null, null)
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "IconPaletteStudio"
                )
                if (!dir.exists()) dir.mkdirs()
                val outFile = File(dir, fileName)
                FileOutputStream(outFile).use { it.write(bytes) }
            }

            val exportDir = File(cacheDir, "exports").apply { if (!exists()) mkdirs() }
            val cacheFile = File(exportDir, fileName)
            FileOutputStream(cacheFile).use { it.write(bytes) }

            runOnUiThread {
                Toast.makeText(
                    this,
                    "Сохранено в Загрузки/IconPaletteStudio/$fileName",
                    Toast.LENGTH_LONG
                ).show()
                if (shareAfter) {
                    shareFile(cacheFile, mimeType)
                }
            }
            cacheFile
        } catch (e: Exception) {
            runOnUiThread {
                Toast.makeText(this, "Ошибка сохранения: ${e.message}", Toast.LENGTH_LONG).show()
            }
            null
        }
    }

    private fun shareFile(file: File, mimeType: String) {
        try {
            val uri = FileProvider.getUriForFile(this, "${applicationContext.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Сохранить или открыть файл"))
        } catch (_: Exception) {
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun saveBase64File(fileName: String, mimeType: String, base64Payload: String, shareAfter: Boolean) {
            val cleanBase64 = base64Payload.substringAfter(",", base64Payload)
            val bytes = Base64.decode(cleanBase64, Base64.DEFAULT)
            saveBytesToDownloads(fileName, mimeType, bytes, shareAfter)
        }

        @JavascriptInterface
        fun installIconsToFolder(iconsJsonArray: String, folderName: String, alsoPackZip: Boolean) {
            try {
                val arr = JSONArray(iconsJsonArray)
                val parsed = ArrayList<PendingIcon>(arr.length())
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "icon_$i.png")
                    val rawB64 = obj.optString("base64", "")
                    if (rawB64.isEmpty()) continue
                    val clean = rawB64.substringAfter(",", rawB64)
                    val bytes = Base64.decode(clean, Base64.DEFAULT)
                    parsed.add(PendingIcon(name, bytes))
                }
                launchFolderPicker(parsed, folderName, alsoPackZip)
            } catch (e: Exception) {
                notifyJsFolderResult(
                    ok = false,
                    folderLabel = "",
                    savedCount = 0,
                    zipName = "",
                    message = "Ошибка разбора списка иконок: ${e.message}"
                )
            }
        }
    }
}
