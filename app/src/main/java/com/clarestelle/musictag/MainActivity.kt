package com.clarestelle.musictag

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.images.ArtworkFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** 音樂標籤（重寫版）：選歌 → 多源搜尋標籤/歌詞/封面 → 寫入檔案 */
class MainActivity : AppCompatActivity() {
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private lateinit var status: TextView
    private lateinit var titleIn: EditText
    private lateinit var artistIn: EditText
    private lateinit var albumIn: EditText
    private lateinit var lyricsIn: EditText
    private lateinit var coverView: ImageView
    private var pickedFile: File? = null
    private var coverBytes: ByteArray? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(48, 48, 48, 48)
        }
        status = TextView(this).apply { text = "選一首歌開始 🎵" }
        coverView = ImageView(this).apply { layoutParams = LinearLayout.LayoutParams(400, 400) }
        titleIn = EditText(this).apply { hint = "歌名" }
        artistIn = EditText(this).apply { hint = "歌手" }
        albumIn = EditText(this).apply { hint = "專輯" }
        lyricsIn = EditText(this).apply { hint = "歌詞"; minLines = 4 }
        val pickBtn = Button(this).apply { text = "🎵 選音樂檔案" }
        val searchBtn = Button(this).apply { text = "🔍 多源搜尋標籤/歌詞/封面" }
        val saveBtn = Button(this).apply { text = "💾 寫入標籤" }
        layout.addView(status); layout.addView(pickBtn); layout.addView(coverView)
        layout.addView(titleIn); layout.addView(artistIn); layout.addView(albumIn)
        layout.addView(searchBtn); layout.addView(lyricsIn); layout.addView(saveBtn)
        setContentView(ScrollView(this).apply { addView(layout) })

        pickBtn.setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "audio/*"; addCategory(Intent.CATEGORY_OPENABLE)
            }, 1)
        }
        searchBtn.setOnClickListener { searchAll() }
        saveBtn.setOnClickListener { saveTags() }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 1 || resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        val name = queryName(uri)
        val ext = name.substringAfterLast('.', "mp3")
        val tmp = File(cacheDir, "picked.$ext")
        contentResolver.openInputStream(uri)?.use { input -> tmp.outputStream().use { input.copyTo(it) } }
        pickedFile = tmp
        // 讀現有標籤
        try {
            val tag = AudioFileIO.read(tmp).tag
            titleIn.setText(tag?.getFirst(FieldKey.TITLE) ?: name.substringBeforeLast('.'))
            artistIn.setText(tag?.getFirst(FieldKey.ARTIST) ?: "")
            albumIn.setText(tag?.getFirst(FieldKey.ALBUM) ?: "")
            lyricsIn.setText(tag?.getFirst(FieldKey.LYRICS) ?: "")
            tag?.firstArtwork?.binaryData?.let { showCover(it) }
            status.text = "已選：$name"
        } catch (e: Exception) {
            titleIn.setText(name.substringBeforeLast('.'))
            status.text = "已選：$name（標籤讀取失敗：${e.message}）"
        }
    }

    private fun queryName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
        }
        return "music.mp3"
    }

    private fun showCover(bytes: ByteArray) {
        coverBytes = bytes
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { coverView.setImageBitmap(it) }
    }

    private fun get(url: String): String =
        client.newCall(Request.Builder().url(url)
            .header("User-Agent", "MusicTag/1.0 (personal)").build())
            .execute().use { it.body?.string() ?: "" }

    /** 多源搜尋：iTunes + Deezer + MusicBrainz 標籤，LRCLIB 歌詞，封面 */
    private fun searchAll() {
        val title = titleIn.text.toString().trim()
        val artist = artistIn.text.toString().trim()
        if (title.isEmpty()) { status.text = "先填歌名 🎵"; return }
        status.text = "多源搜尋中…"
        CoroutineScope(Dispatchers.Main).launch {
            try {
                val r = withContext(Dispatchers.IO) { fetchSources(title, artist) }
                if (r.title.isNotEmpty()) titleIn.setText(r.title)
                if (r.artist.isNotEmpty()) artistIn.setText(r.artist)
                if (r.album.isNotEmpty()) albumIn.setText(r.album)
                if (r.lyrics.isNotEmpty()) lyricsIn.setText(r.lyrics)
                r.cover?.let { showCover(it) }
                status.text = "搜尋完成 ✅ 來源：${r.sources.joinToString("、")}"
            } catch (e: Exception) {
                status.text = "搜尋失敗：${e.message}"
            }
        }
    }

    data class Result(var title: String = "", var artist: String = "", var album: String = "",
                      var lyrics: String = "", var cover: ByteArray? = null,
                      val sources: MutableList<String> = mutableListOf())

    private fun fetchSources(title: String, artist: String): Result {
        val r = Result()
        val q = URLEncoder.encode("$title $artist", "UTF-8")
        // iTunes Search
        runCatching {
            val arr = JSONObject(get("https://itunes.apple.com/search?term=$q&media=music&limit=1"))
                .getJSONArray("results")
            if (arr.length() > 0) {
                val o = arr.getJSONObject(0)
                r.title = o.optString("trackName"); r.artist = o.optString("artistName")
                r.album = o.optString("collectionName")
                val art = o.optString("artworkUrl100").replace("100x100", "600x600")
                if (art.isNotEmpty()) r.cover = client.newCall(Request.Builder().url(art).build())
                    .execute().use { it.body?.bytes() }
                r.sources.add("iTunes")
            }
        }
        // Deezer 補漏
        if (r.album.isEmpty() || r.cover == null) runCatching {
            val arr = JSONObject(get("https://api.deezer.com/search?q=$q&limit=1")).getJSONArray("data")
            if (arr.length() > 0) {
                val o = arr.getJSONObject(0)
                if (r.title.isEmpty()) r.title = o.optString("title")
                if (r.artist.isEmpty()) r.artist = o.getJSONObject("artist").optString("name")
                val alb = o.getJSONObject("album")
                if (r.album.isEmpty()) r.album = alb.optString("title")
                if (r.cover == null) alb.optString("cover_big").takeIf { it.isNotEmpty() }?.let { u ->
                    r.cover = client.newCall(Request.Builder().url(u).build()).execute().use { it.body?.bytes() }
                }
                r.sources.add("Deezer")
            }
        }
        // MusicBrainz 補漏
        if (r.album.isEmpty()) runCatching {
            val mq = URLEncoder.encode("recording:\"$title\" AND artist:\"$artist\"", "UTF-8")
            val arr = JSONObject(get("https://musicbrainz.org/ws/2/recording/?query=$mq&fmt=json&limit=1"))
                .getJSONArray("recordings")
            if (arr.length() > 0) {
                val o = arr.getJSONObject(0)
                if (r.title.isEmpty()) r.title = o.optString("title")
                o.optJSONArray("releases")?.optJSONObject(0)?.let { r.album = it.optString("title") }
                r.sources.add("MusicBrainz")
            }
        }
        // LRCLIB 歌詞
        runCatching {
            val t = URLEncoder.encode(r.title.ifEmpty { title }, "UTF-8")
            val a = URLEncoder.encode(r.artist.ifEmpty { artist }, "UTF-8")
            val arr = JSONArray(get("https://lrclib.net/api/search?track_name=$t&artist_name=$a"))
            if (arr.length() > 0) {
                val o = arr.getJSONObject(0)
                r.lyrics = o.optString("syncedLyrics").ifEmpty { o.optString("plainLyrics") }
                if (r.lyrics.isNotEmpty()) r.sources.add("LRCLIB")
            }
        }
        return r
    }

    private fun saveTags() {
        val f = pickedFile ?: run { status.text = "先選音樂檔案 🎵"; return }
        CoroutineScope(Dispatchers.Main).launch {
            try {
                withContext(Dispatchers.IO) {
                    val audio = AudioFileIO.read(f)
                    val tag = audio.tagOrCreateAndSetDefault
                    tag.setField(FieldKey.TITLE, titleIn.text.toString())
                    tag.setField(FieldKey.ARTIST, artistIn.text.toString())
                    tag.setField(FieldKey.ALBUM, albumIn.text.toString())
                    if (lyricsIn.text.isNotEmpty()) tag.setField(FieldKey.LYRICS, lyricsIn.text.toString())
                    coverBytes?.let { bytes ->
                        val img = File(cacheDir, "cover.jpg").apply { writeBytes(bytes) }
                        tag.deleteArtworkField()
                        tag.setField(ArtworkFactory.createArtworkFromFile(img))
                    }
                    audio.commit()
                }
                status.text = "寫入完成 ✅ 檔案在快取，正式版將寫回原位置"
            } catch (e: Exception) {
                status.text = "寫入失敗：${e.message}"
            }
        }
    }
}
