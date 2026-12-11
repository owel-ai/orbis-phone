package com.example.llama

import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import com.google.android.material.floatingactionbutton.FloatingActionButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Orbis Coder on Android: llama.cpp in the app, model downloaded once, then fully offline.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var statusTv: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var messagesRv: RecyclerView
    private lateinit var userInputEt: EditText
    private lateinit var userActionFab: FloatingActionButton

    private var engine: InferenceEngine? = null
    private var generationJob: Job? = null
    private var busy = false
    private var isModelReady = false

    private val messages = mutableListOf<Message>()
    private val lastAssistantMsg = StringBuilder()
    private val messageAdapter = MessageAdapter(messages)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        statusTv = findViewById(R.id.status)
        progressBar = findViewById(R.id.progress)
        messagesRv = findViewById(R.id.messages)
        messagesRv.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        messagesRv.adapter = messageAdapter
        userInputEt = findViewById(R.id.user_input)
        userActionFab = findViewById(R.id.fab)

        statusTv.setOnClickListener {
            if (!busy && generationJob?.isActive != true) pickModel()
        }
        userActionFab.setOnClickListener {
            if (isModelReady) handleUserInput() else pickModel()
        }

        lifecycleScope.launch { restoreOrPick() }
    }

    private fun modelsDir(): File =
        File(filesDir, DIRECTORY_MODELS).also { if (!it.exists()) it.mkdirs() }

    private fun existingModel(): File? {
        for (m in MODELS) {
            val f = File(modelsDir(), m.fileName)
            if (f.exists() && f.length() > 50L * 1024 * 1024) return f
        }
        return null
    }

    private suspend fun restoreOrPick() {
        val found = existingModel()
        if (found != null) {
            loadModel(found)
        } else {
            setStatus("No model on this phone yet. Tap here to download one.", false)
            pickModel()
        }
    }

    private fun pickModel() {
        val labels = MODELS.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Choose a model")
            .setMessage("Downloaded once, then the app works offline. Base models: Qwen2.5-Coder (Apache-2.0).")
            .setItems(labels) { _, which -> startDownload(MODELS[which]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startDownload(opt: ModelOption) {
        if (busy) return
        busy = true
        lifecycleScope.launch {
            val dest = File(modelsDir(), opt.fileName)
            try {
                setStatus("Downloading ${opt.label} ...", true)
                downloadModel(opt, dest)
                setStatus("Download done. Loading the model ...", true)
                loadModel(dest)
            } catch (t: Throwable) {
                Log.e(TAG, "download failed", t)
                isModelReady = false
                setStatus("Download failed: ${t.message ?: t.javaClass.simpleName}. Tap to try again.", false)
            } finally {
                busy = false
                progressBar.visibility = View.GONE
            }
        }
    }

    private suspend fun downloadModel(opt: ModelOption, dest: File) = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            var current = URL(opt.url)
            var hops = 0
            while (hops < 8) {
                conn = (current.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 30_000
                    readTimeout = 60_000
                    setRequestProperty("User-Agent", "OrbisCoderAndroid/0.1")
                }
                val code = conn.responseCode
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    val loc = conn.getHeaderField("Location") ?: break
                    current = URL(current, loc)
                    hops += 1
                    conn.disconnect()
                    continue
                }
                if (code != 200) throw RuntimeException("server said HTTP $code")

                val total = if (conn.contentLengthLong > 0L) conn.contentLengthLong else opt.bytes
                val tmp = File(dest.path + ".part")
                if (tmp.exists()) tmp.delete()

                conn.inputStream.use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(256 * 1024)
                        var done = 0L
                        var lastShown = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (done - lastShown > 4L * 1024 * 1024 || done == total) {
                                lastShown = done
                                val pct = (done * 1000L / total).toInt().coerceIn(0, 1000)
                                val text = "Downloading ${opt.label}: " +
                                    "${done / (1024 * 1024)} of ${total / (1024 * 1024)} MB"
                                withContext(Dispatchers.Main) {
                                    progressBar.progress = pct
                                    statusTv.text = text
                                }
                            }
                        }
                    }
                }

                if (tmp.length() < total - 1024L) throw RuntimeException("download stopped early")
                if (dest.exists()) dest.delete()
                if (!tmp.renameTo(dest)) throw RuntimeException("could not save the model file")
                return@withContext
            }
            throw RuntimeException("too many redirects")
        } finally {
            conn?.disconnect()
        }
    }

    private suspend fun loadModel(file: File) {
        try {
            setStatus("Loading ${file.name} ...", true)
            val e = engine ?: withContext(Dispatchers.Default) {
                AiChat.getInferenceEngine(applicationContext)
            }.also { engine = it }
            withContext(Dispatchers.IO) { e.loadModel(file.path) }
            try {
                withContext(Dispatchers.IO) {
                    e.setSystemPrompt(
                        "You are Orbis Coder, a small coding assistant running on this phone. " +
                            "Answer with code first, then one short line of explanation."
                    )
                }
            } catch (t: Throwable) {
                Log.w(TAG, "system prompt not set", t)
            }
            isModelReady = true
            setStatus("Ready: ${file.name}. Fully offline. Ask for code below.", false)
            userInputEt.isEnabled = true
            userInputEt.hint = "Ask for code..."
        } catch (t: Throwable) {
            Log.e(TAG, "load failed", t)
            isModelReady = false
            setStatus("Could not load the model: ${t.message ?: t.javaClass.simpleName}. Tap to pick another.", false)
        } finally {
            progressBar.visibility = View.GONE
        }
    }

    private suspend fun setStatus(text: String, showProgress: Boolean) = withContext(Dispatchers.Main) {
        statusTv.text = text
        progressBar.visibility = if (showProgress) View.VISIBLE else View.GONE
        if (!showProgress) progressBar.progress = 0
    }

    private fun handleUserInput() {
        val userMsg = userInputEt.text.toString()
        if (userMsg.isEmpty()) {
            Toast.makeText(this, "Type something first", Toast.LENGTH_SHORT).show()
            return
        }
        val e = engine ?: return
        userInputEt.text = null
        userInputEt.isEnabled = false
        userActionFab.isEnabled = false

        messages.add(Message(UUID.randomUUID().toString(), userMsg, true))
        lastAssistantMsg.clear()
        messages.add(Message(UUID.randomUUID().toString(), "", false))
        messageAdapter.notifyItemInserted(messages.size - 1)
        messagesRv.scrollToPosition(messages.size - 1)

        generationJob = lifecycleScope.launch(Dispatchers.Default) {
            e.sendUserPrompt(userMsg)
                .onCompletion {
                    withContext(Dispatchers.Main) {
                        userInputEt.isEnabled = true
                        userActionFab.isEnabled = true
                    }
                }
                .collect { token ->
                    withContext(Dispatchers.Main) {
                        val idx = messages.size - 1
                        if (idx >= 0 && !messages[idx].isUser) {
                            messages[idx] = messages[idx].copy(content = lastAssistantMsg.append(token).toString())
                            messageAdapter.notifyItemChanged(idx)
                            messagesRv.scrollToPosition(idx)
                        }
                    }
                }
        }
    }

    override fun onStop() {
        generationJob?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        try {
            engine?.destroy()
        } catch (t: Throwable) {
            Log.w(TAG, "engine destroy failed", t)
        }
        super.onDestroy()
    }

    private data class ModelOption(
        val id: String,
        val label: String,
        val fileName: String,
        val url: String,
        val bytes: Long
    )

    companion object {
        private val TAG = "OrbisMain"
        private const val DIRECTORY_MODELS = "models"

        private val MODELS = listOf(
            ModelOption(
                "orbis-1.5b",
                "Orbis Coder 1.5B - 986 MB (best quality)",
                "orbis-1.5b-q4km.gguf",
                "https://huggingface.co/owel-ai/orbis-coder-1.5b-GGUF/resolve/main/orbis-coder-1.5b-Q4_K_M.gguf",
                986048608L
            ),
            ModelOption(
                "orbis-0.5b",
                "Orbis Light 0.5B - 379 MB (low RAM phones)",
                "orbis-light-0.5b-q4km.gguf",
                "https://huggingface.co/bartowski/Qwen2.5-Coder-0.5B-Instruct-GGUF/resolve/main/Qwen2.5-Coder-0.5B-Instruct-Q4_K_M.gguf",
                397808288L
            )
        )
    }
}
