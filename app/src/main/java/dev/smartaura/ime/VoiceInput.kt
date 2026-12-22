package dev.smartaura.ime

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * IME の中で動かす音声入力（端末標準の音声認識サービスを使う）。
 * 話している途中の文字は onPartial、確定した文字は onFinal に渡す。
 * 他の IME に切り替えないので、話している間もスマホからのカーソル操作などがそのまま使える。
 */
class VoiceInput(
    private val ctx: Context,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onState: (String, String?) -> Unit, // state: listening / idle / error
) {
    private var rec: SpeechRecognizer? = null
    /** オンの間は、ひと区切りごとに確定して、また聞き取りを続ける（もう一度押すまで続く） */
    var listening = false
        private set
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    /** 連続セッションが使えないサービスだと分かったら、区切りごとに張り直す方式に戻す */
    private var segmentedOk = true
    private var sessionStartedAt = 0L

    fun toggle() = if (listening) stop() else start()

    // ---- 区切りごとの開き直しで鳴る「ピコン」を消す ----
    // 標準の認識サービスは連続セッション非対応で、区切りごとに開始音が鳴る。
    // 2回目以降の開き直しの間だけ効果音の出る音量をミュートし、準備ができたら戻す（最初の1回の音は合図として残す）。
    private val audio = ctx.getSystemService(android.media.AudioManager::class.java)
    private val beepStreams = intArrayOf(android.media.AudioManager.STREAM_MUSIC,
        android.media.AudioManager.STREAM_NOTIFICATION, android.media.AudioManager.STREAM_SYSTEM)
    private var muted = false
    private fun muteBeep() {
        if (muted) return
        muted = true
        for (st in beepStreams) runCatching { audio.adjustStreamVolume(st, android.media.AudioManager.ADJUST_MUTE, 0) }
        main.postDelayed(unmuteRunnable, 1500) // 念のため、何があっても1.5秒で戻す
    }
    private val unmuteRunnable = Runnable { unmuteBeep() }
    private fun unmuteBeep() {
        main.removeCallbacks(unmuteRunnable)
        if (!muted) return
        muted = false
        for (st in beepStreams) runCatching { audio.adjustStreamVolume(st, android.media.AudioManager.ADJUST_UNMUTE, 0) }
    }
    private var firstInSession = true

    fun start() {
        if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onState("error", "マイクの許可がありません。アプリ「Smart Aura IME」を開いて許可してください"); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) { onState("error", "音声認識サービスがありません"); return }
        listening = true
        firstInSession = true
        onState("listening", null)
        listenOnce()
    }

    private fun listenOnce() {
        if (!listening) return
        val r = rec ?: createRecognizer().also { rec = it; it.setRecognitionListener(listener) }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, java.util.Locale.getDefault().toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
        if (android.os.Build.VERSION.SDK_INT >= 33 && segmentedOk) {
            // 連続セッション: マイクは開きっぱなしで、ひと区切りごとに onSegmentResults で文が届く
            // （標準キーボードの音声入力と同じ、止めるまで聞き続ける方式）。長く黙ると終わるので、その時は張り直す
            intent.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 60_000L)
        } else {
            // 区切りを長めに: 5秒黙るまでは1回とみなす、最低15秒は聞く（認識サービスが従えば、開き直しの回数が減る）
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 5000L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 5000L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 15000L)
        }
        sessionStartedAt = android.os.SystemClock.elapsedRealtime()
        ready = false
        // （開き直しの音を消すミュートは副作用の割に意味が薄いので使わない）
        firstInSession = false
        r.startListening(intent)
        // 端末内エンジンは日本語データが無いと何も返さず固まることがある → 2秒で準備できなければ標準サービスへ
        if (onDevice) main.postDelayed(readyWatchdog, 2000)
    }

    /**
     * 端末内の認識エンジン（オンデバイス）があればそちらを優先。
     * 標準のサービスは連続セッションに対応しておらず、区切りごとにマイクを開き直す（ピコン音が鳴る）ため。
     */
    private var onDevice = true
    private var ready = false
    private val readyWatchdog = Runnable {
        if (listening && !ready && onDevice) {
            Log.i("VoiceInput", "on-device not ready, fallback to default")
            onDevice = false; rec?.cancel(); rec?.destroy(); rec = null; segmentedOk = true
            listenOnce()
        }
    }
    private fun createRecognizer(): SpeechRecognizer {
        if (onDevice && android.os.Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)) {
            Log.i("VoiceInput", "using on-device recognizer")
            return SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
        }
        Log.i("VoiceInput", "using default recognizer")
        return SpeechRecognizer.createSpeechRecognizer(ctx)
    }

    /** オフにする。話している途中の分は確定してから止まる */
    fun stop() {
        unmuteBeep()
        listening = false
        onState("idle", null)
        rec?.stopListening() // 途中の分は onResults で確定される
    }

    fun cancel() {
        listening = false; rec?.cancel(); onPartial(""); onState("idle", null)
    }

    fun destroy() { unmuteBeep(); listening = false; main.removeCallbacksAndMessages(null); rec?.destroy(); rec = null }

    private val listener = object : RecognitionListener {
        override fun onPartialResults(b: Bundle?) {
            b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let(onPartial)
        }
        // 連続セッション: 区切りごとの確定
        override fun onSegmentResults(b: Bundle) {
            val text = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            Log.i("VoiceInput", "segment ${text.length} chars")
            onFinal(text)
        }
        override fun onEndOfSegmentedSession() {
            Log.i("VoiceInput", "segmented session end")
            if (listening) main.post { listenOnce() } // 長く黙って終わった → オンのままなら張り直す
        }
        override fun onResults(b: Bundle?) {
            Log.i("VoiceInput", "results (non-segmented) after ${android.os.SystemClock.elapsedRealtime() - sessionStartedAt}ms")
            // 連続セッションを頼んだのに普通の結果が来た = このサービスは未対応。以後は張り直し方式
            if (segmentedOk && android.os.Build.VERSION.SDK_INT >= 33) { Log.i("VoiceInput", "segmented not supported"); segmentedOk = false }
            val text = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            onFinal(text)
            if (listening) main.post { listenOnce() } // オンのままなら続けて聞く
        }
        override fun onError(error: Int) {
            Log.w("VoiceInput", "error $error")
            onPartial("")
            // オンデバイスで始められなかった（言語データが無い等）→ 標準のサービスに切り替えて再挑戦
            if (listening && onDevice && rec != null && android.os.SystemClock.elapsedRealtime() - sessionStartedAt < 1500 &&
                error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                Log.i("VoiceInput", "on-device failed ($error), fallback to default")
                onDevice = false; rec?.destroy(); rec = null; segmentedOk = true
                main.postDelayed({ listenOnce() }, 100); return
            }
            // 連続セッションの指定で始められなかった（すぐエラー）なら、張り直し方式に切り替えて再挑戦
            if (listening && segmentedOk && android.os.SystemClock.elapsedRealtime() - sessionStartedAt < 400 &&
                error != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                Log.i("VoiceInput", "segmented start failed ($error), fallback"); segmentedOk = false
                main.postDelayed({ listenOnce() }, 100); return
            }
            // 何も聞こえなかっただけなら、オンのまま聞き直す
            if (listening && (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                main.postDelayed({ listenOnce() }, 100); return
            }
            if (listening && error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) { main.postDelayed({ listenOnce() }, 300); return }
            if (!listening) return // 自分で止めた
            listening = false
            val msg = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> null // 何も話さなかった
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "マイクの許可がありません"
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ネットワークエラー"
                else -> "音声認識エラー ($error)"
            }
            onState(if (msg == null) "idle" else "error", msg)
        }
        override fun onReadyForSpeech(p: Bundle?) { ready = true; main.removeCallbacks(readyWatchdog)
            main.removeCallbacks(unmuteRunnable); main.postDelayed(unmuteRunnable, 350) // 開始音が鳴り終わってから戻す
 Log.i("VoiceInput", "ready (onDevice=$onDevice)") }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(v: Float) {}
        override fun onBufferReceived(b: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(t: Int, p: Bundle?) {}
    }
}
