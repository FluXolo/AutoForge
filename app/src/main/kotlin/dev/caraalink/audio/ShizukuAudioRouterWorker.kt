package dev.caraalink.audio

import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Looper
import android.os.Process
import androidx.annotation.RequiresApi
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Standalone shell-privileged (`uid=2000` / `uid=0`) `app_process` worker invoked directly via
 * `Shizuku.newProcess` (zero `/system/bin/sh`).
 *
 * Registers an Android `AudioPolicy` (`MODIFY_AUDIO_ROUTING`) with `ROUTE_FLAG_LOOP_BACK` and
 * `fixedVolume` to capture 48 kHz 16-bit stereo lossless PCM from phone media apps (Spotify,
 * YouTube Music, Anghami, Waze, Maps) while explicitly excluding AutoForge's own UID
 * (`RULE_EXCLUDE_UID`) to guarantee zero feedback loops.
 *
 * Triple fail-safe against leaving the phone muted on crash:
 * 1. Dedicated stdin EOF watchdog immediately unregisters `AudioPolicy` and exits if AutoForge dies.
 * 2. Loopback TCP socket EOF / IO error exits the pump loop and triggers `finally` cleanup.
 * 3. `AudioPolicy` itself is also bound to this process's death in `AudioService`.
 */
object ShizukuAudioRouterWorker {

    private const val SHELL_PACKAGE = "com.android.shell"
    private const val RULE_MATCH_ATTRIBUTE_USAGE = 0x1
    private const val RULE_EXCLUDE_UID_FALLBACK = 0x8004 // RULE_EXCLUSION_MASK (0x8000) | RULE_MATCH_UID (0x4)
    private const val ROUTE_FLAG_LOOP_BACK = 0x2
    private const val CHUNKS_PER_SECOND = 50 // 20 ms chunks = 3840 bytes at 48 kHz stereo 16-bit

    private val stopping = AtomicBoolean(false)
    @Volatile private var activePolicy: Any? = null
    @Volatile private var activeRecord: AudioRecord? = null
    @Volatile private var activeAudioManager: AudioManager? = null
    @Volatile private var activeSocket: Socket? = null

    @JvmStatic
    fun main(args: Array<String>) {
        var exitCode = 0
        try {
            if (Looper.myLooper() == null) {
                @Suppress("DEPRECATION")
                Looper.prepareMainLooper()
            }
            val stdinReader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
            val cfgLine = stdinReader.readLine()
            if (cfgLine.isNullOrBlank()) {
                println("ERR:missing_config")
                exitProcess(1)
            }
            val cfg = JSONObject(cfgLine)
            val port = cfg.optInt("port", 0)
            val token = cfg.optString("token", "")
            val excludeUid = cfg.optInt("excludeUid", -1)
            val sampleRate = cfg.optInt("sampleRate", 48_000).coerceIn(16_000, 96_000)
            val channels = cfg.optInt("channels", 2).coerceIn(1, 2)
            val includeNav = cfg.optBoolean("includeNav", true)

            if (port !in 1..65535 || token.length < 32) {
                println("ERR:invalid_config")
                exitProcess(2)
            }

            // Watchdog thread: if AutoForge exits, crashes, or closes stdin, tear down AudioPolicy immediately!
            Thread({
                try {
                    while (stdinReader.readLine() != null) {
                        // Any explicit "STOP" command also tears down immediately.
                        break
                    }
                } catch (_: Throwable) {
                } finally {
                    teardownAndExit(0)
                }
            }, "af-audio-watchdog").apply { isDaemon = true; start() }

            val baseContext = obtainSystemContext()
            val shellCtx = buildShellContext(baseContext)
            val audioManager = baseContext.getSystemService(AudioManager::class.java)
                ?: error("AudioManager unavailable")
            activeAudioManager = audioManager

            val channelMask = if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build()

            val usages = if (includeNav) {
                intArrayOf(
                    AudioAttributes.USAGE_MEDIA,
                    AudioAttributes.USAGE_GAME,
                    AudioAttributes.USAGE_UNKNOWN,
                    AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                )
            } else {
                intArrayOf(
                    AudioAttributes.USAGE_MEDIA,
                    AudioAttributes.USAGE_GAME,
                    AudioAttributes.USAGE_UNKNOWN,
                )
            }

            val mix = buildMix(format, excludeUid, usages)
            val policy = buildPolicy(baseContext, mix)
            val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
            val regResult = AudioManager::class.java
                .getMethod("registerAudioPolicy", policyClass)
                .invoke(audioManager, policy) as Int
            if (regResult != 0) {
                println("ERR:registerAudioPolicy=$regResult")
                exitProcess(3)
            }
            activePolicy = policy

            val record = buildRecord(shellCtx, mix, format)
            activeRecord = record

            val sock = Socket()
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress("127.0.0.1", port), 4_000)
            activeSocket = sock
            val out = sock.getOutputStream()
            out.write((token + "\n").toByteArray(Charsets.US_ASCII))
            out.flush()

            record.startRecording()
            println("OK:ROUTING:${sampleRate}Hz:${channels}ch")
            System.out.flush()

            val chunkBytes = (sampleRate / CHUNKS_PER_SECOND) * channels * 2
            val buf = ByteArray(chunkBytes.coerceAtLeast(1024))
            while (!stopping.get()) {
                val n = record.read(buf, 0, buf.size)
                if (n > 0) {
                    out.write(buf, 0, n)
                } else if (n < 0) {
                    break
                }
            }
        } catch (t: Throwable) {
            val root = t.cause ?: t
            println("ERR:${root.javaClass.simpleName}:${root.message}")
            System.out.flush()
            exitCode = 4
        } finally {
            cleanup()
        }
        exitProcess(exitCode)
    }

    private fun teardownAndExit(code: Int) {
        if (stopping.compareAndSet(false, true)) {
            cleanup()
            exitProcess(code)
        }
    }

    @Synchronized
    private fun cleanup() {
        stopping.set(true)
        activeRecord?.let { rec ->
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
        activeRecord = null
        val am = activeAudioManager
        val pol = activePolicy
        activePolicy = null
        if (am != null && pol != null) {
            runCatching {
                val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
                AudioManager::class.java.getMethod("unregisterAudioPolicy", policyClass).invoke(am, pol)
            }
        }
        activeSocket?.let { runCatching { it.close() } }
        activeSocket = null
    }

    private fun obtainSystemContext(): Context {
        val atClass = Class.forName("android.app.ActivityThread")
        val existing = runCatching { atClass.getMethod("currentActivityThread").invoke(null) }.getOrNull()
        val thread = existing ?: atClass.getMethod("systemMain").invoke(null)
        return atClass.getMethod("getSystemContext").invoke(thread) as Context
    }

    private fun buildShellContext(base: Context): Context =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ShellContextApi31(base)
        } else {
            ShellContextLegacy(base)
        }

    private class ShellContextLegacy(base: Context) : ContextWrapper(base) {
        override fun getOpPackageName(): String = SHELL_PACKAGE
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private class ShellContextApi31(base: Context) : ContextWrapper(base) {
        override fun getOpPackageName(): String = SHELL_PACKAGE

        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(Process.myUid())
                .setPackageName(SHELL_PACKAGE)
                .setPid(Process.myPid())
                .build()
    }

    private fun buildMix(format: AudioFormat, excludeUid: Int, usages: IntArray): Any {
        val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val ruleBuilder = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            .getConstructor()
            .newInstance()
        val addRule = ruleBuilder.javaClass.getMethod(
            "addRule",
            AudioAttributes::class.java,
            Int::class.javaPrimitiveType,
        )
        for (usage in usages) {
            addRule.invoke(
                ruleBuilder,
                AudioAttributes.Builder().setUsage(usage).build(),
                RULE_MATCH_ATTRIBUTE_USAGE,
            )
        }
        if (excludeUid > 0) {
            val ruleExcludeUid = runCatching {
                ruleClass.getField("RULE_EXCLUDE_UID").getInt(null)
            }.getOrDefault(RULE_EXCLUDE_UID_FALLBACK)
            // Exclude AutoForge's own app UID so our AudioTrack playback never feeds back into the mix!
            runCatching {
                val excludeMethod = ruleBuilder.javaClass.getMethod(
                    "excludeMixRule",
                    Int::class.javaPrimitiveType,
                    Any::class.java,
                )
                val ruleMatchUid = runCatching {
                    ruleClass.getField("RULE_MATCH_UID").getInt(null)
                }.getOrDefault(0x4)
                excludeMethod.invoke(ruleBuilder, ruleMatchUid, excludeUid)
            }.onFailure {
                val addMixRule = ruleBuilder.javaClass.getMethod(
                    "addMixRule",
                    Int::class.javaPrimitiveType,
                    Any::class.java,
                )
                addMixRule.invoke(ruleBuilder, ruleExcludeUid, excludeUid)
            }
        }
        val rule = ruleBuilder.javaClass.getMethod("build").invoke(ruleBuilder)
        val mixBuilder = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
            .getConstructor(ruleClass)
            .newInstance(rule)
        mixBuilder.javaClass.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, format)
        mixBuilder.javaClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType)
            .invoke(mixBuilder, ROUTE_FLAG_LOOP_BACK)
        return mixBuilder.javaClass.getMethod("build").invoke(mixBuilder)
            ?: error("AudioMix.Builder.build returned null")
    }

    private fun buildPolicy(context: Context, mix: Any): Any {
        val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
        val builder = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            .getConstructor(Context::class.java)
            .newInstance(context)
        builder.javaClass.getMethod("addMix", mixClass).invoke(builder, mix)
        return builder.javaClass.getMethod("build").invoke(builder)
            ?: error("AudioPolicy.Builder.build returned null")
    }

    private fun buildRecord(shellCtx: Context, mix: Any, format: AudioFormat): AudioRecord {
        val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
        val address = mixClass.getMethod("getRegistration").invoke(mix) as String
        val attrBuilder = AudioAttributes.Builder()
        AudioAttributes.Builder::class.java
            .getMethod("setInternalCapturePreset", Int::class.javaPrimitiveType)
            .invoke(attrBuilder, MediaRecorder.AudioSource.REMOTE_SUBMIX)
        val addTag = AudioAttributes.Builder::class.java.getMethod("addTag", String::class.java)
        addTag.invoke(attrBuilder, "addr=$address")
        addTag.invoke(attrBuilder, "fixedVolume")

        val minBuf = AudioRecord.getMinBufferSize(format.sampleRate, format.channelMask, format.encoding)
        val builder = AudioRecord.Builder()
        AudioRecord.Builder::class.java
            .getMethod("setAudioAttributes", AudioAttributes::class.java)
            .invoke(builder, attrBuilder.build())
        builder
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuf, 4096) * 4)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setContext(shellCtx)
        }
        val rec = builder.build()
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            error("AudioRecord failed to initialize for remote submix")
        }
        return rec
    }
}
