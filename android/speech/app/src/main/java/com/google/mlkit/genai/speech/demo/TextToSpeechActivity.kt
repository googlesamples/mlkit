/*
 * Copyright 2026 Google LLC. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.mlkit.genai.speech.demo

import android.graphics.Rect
import android.media.AudioAttributes
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.util.Log
import android.view.View
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.texttospeech.SpeechSynthesis
import com.google.mlkit.genai.texttospeech.SpeechSynthesizer
import com.google.mlkit.genai.texttospeech.SpeechSynthesizerRequest
import com.google.mlkit.genai.texttospeech.SpeechSynthesizerResponse
import com.google.mlkit.genai.texttospeech.VoiceInfo
import com.google.mlkit.genai.texttospeech.speechSynthesizerOptions
import java.text.DecimalFormat
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class TextToSpeechActivity : ComponentActivity() {

  private var speechSynthesizer: SpeechSynthesizer? = null

  // Main screen: only what is needed to speak.
  private lateinit var inputText: TextInputEditText
  private lateinit var speakButton: Button
  private lateinit var stopButton: Button
  private lateinit var voiceSummary: TextView
  private lateinit var statusText: TextView
  private lateinit var spokenTextScroll: ScrollView
  private lateinit var spokenTextCard: View
  private lateinit var spokenText: TextView
  private lateinit var downloadProgressBar: ProgressBar

  // Voice settings bottom sheet. It is created once and reused, so its state survives dismissal.
  private lateinit var settingsSheet: BottomSheetDialog
  private lateinit var localeSpinner: AutoCompleteTextView
  private lateinit var earconSpinner: AutoCompleteTextView
  private lateinit var playEarconButton: Button
  private lateinit var fallbackSwitch: SwitchMaterial
  private lateinit var highlightSwitch: SwitchMaterial
  private lateinit var voicesEmptyText: TextView
  // One item_voice row per entry in voicesList, in the same order.
  private lateinit var voicesContainer: LinearLayout

  private var voicesList = emptyList<VoiceInfo>()
  // Last known FeatureStatus of each voice in voicesList, keyed by voice name.
  private val voiceStatuses = mutableMapOf<String, Int>()
  private var selectedVoice: VoiceInfo? = null
  private var voiceSelectionInProgress = false
  // Locale of the last successful voice query. initSpeechSynthesizer() builds the client with it,
  // so toggling the fallback switch keeps the language the user is working in.
  private var currentLocale: Locale = Locale.US
  private var earconsMap = emptyMap<String, Uri>()
  private var downloadJob: Job? = null
  private var queryVoicesJob: Job? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(R.layout.activity_text_to_speech)

    inputText = findViewById(R.id.input_text)
    speakButton = findViewById(R.id.speak_button)
    stopButton = findViewById(R.id.stop_button)
    voiceSummary = findViewById(R.id.voice_summary)
    statusText = findViewById(R.id.status_text)
    spokenTextScroll = findViewById(R.id.spoken_text_scroll)
    spokenTextCard = findViewById(R.id.spoken_text_card)
    spokenText = findViewById(R.id.spoken_text)
    downloadProgressBar = findViewById(R.id.download_progress_bar)

    findViewById<View>(R.id.button_back).setOnClickListener { finish() }
    findViewById<View>(R.id.button_voice_settings).setOnClickListener { showVoiceSettings() }
    voiceSummary.setOnClickListener { showVoiceSettings() }

    setupVoiceSettingsSheet()

    // Disable buttons until initialized
    setButtonsEnabled(false)

    lifecycleScope.launch {
      earconsMap = loadEarconsAsync()
      setupEarconSpinner()
      initSpeechSynthesizer(fallbackSwitch.isChecked)
      setButtonsEnabled(true)
      reloadVoices()
    }

    speakButton.setOnClickListener { speakText() }
    stopButton.setOnClickListener { stopSpeaking() }
    playEarconButton.setOnClickListener { playEarcon() }
  }

  override fun onDestroy() {
    super.onDestroy()
    settingsSheet.dismiss()
    downloadJob?.cancel()
    speechSynthesizer?.close()
  }

  /** Builds the voice settings sheet. Every change in it applies immediately. */
  private fun setupVoiceSettingsSheet() {
    val sheetView = View.inflate(this, R.layout.sheet_voice_settings, null)
    settingsSheet = BottomSheetDialog(this)
    settingsSheet.setContentView(sheetView)
    settingsSheet.behavior.skipCollapsed = true

    localeSpinner = sheetView.findViewById(R.id.locale_spinner)
    earconSpinner = sheetView.findViewById(R.id.earcon_spinner)
    playEarconButton = sheetView.findViewById(R.id.play_earcon_button)
    fallbackSwitch = sheetView.findViewById(R.id.switch_voice_fallback)
    highlightSwitch = sheetView.findViewById(R.id.switch_word_highlighting)
    voicesEmptyText = sheetView.findViewById(R.id.voices_empty_text)

    // Setup locale dropdown. Picking a locale reloads the voices.
    val localeAdapter =
      ArrayAdapter.createFromResource(
        this,
        R.array.languages_array,
        android.R.layout.simple_dropdown_item_1line,
      )
    localeSpinner.setAdapter(localeAdapter)
    localeSpinner.setText(localeAdapter.getItem(0).toString(), false)
    localeSpinner.setOnItemClickListener { _, _, _, _ -> reloadVoices() }

    fallbackSwitch.setOnCheckedChangeListener { _, isChecked ->
      initSpeechSynthesizer(voiceFallbackEnabled = isChecked)
      statusText.text =
        getString(
          if (isChecked) R.string.text_fallback_enabled else R.string.text_fallback_disabled
        )
    }

    // Turning highlighting off clears the current highlight; the spoken text stays in the card.
    highlightSwitch.setOnCheckedChangeListener { _, isChecked ->
      if (!isChecked) {
        spokenText.text = spokenText.text.toString()
      }
    }

    voicesContainer = sheetView.findViewById(R.id.voices_list)
  }

  private fun showVoiceSettings() {
    settingsSheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
    settingsSheet.show()
  }

  private fun reloadVoices() {
    queryVoicesJob?.cancel()
    queryVoicesJob = lifecycleScope.launch { queryVoices() }
  }

  private suspend fun queryVoices() {
    downloadJob?.cancel()
    downloadJob = null
    downloadProgressBar.visibility = View.GONE

    val languageTag = localeSpinner.text.toString().trim()
    val selectedLocale =
      try {
        val locale = Locale.Builder().setLanguageTag(languageTag).build()
        if (
          locale == Locale.ROOT || !locale.toLanguageTag().equals(languageTag, ignoreCase = true)
        ) {
          throw java.util.IllformedLocaleException("Invalid language tag")
        }
        locale
      } catch (e: Exception) {
        Toast.makeText(
            this,
            getString(R.string.toast_invalid_language_tag, languageTag),
            Toast.LENGTH_SHORT,
          )
          .show()
        return
      }

    currentLocale = selectedLocale
    voicesList = speechSynthesizer?.getSupportedVoices(selectedLocale) ?: emptyList()
    voiceStatuses.clear()
    selectedVoice = null // Reset selected voice
    showVoiceRows()
    updateVoiceSummary()

    statusText.text = getString(R.string.text_found_voices, voicesList.size, languageTag)

    // Fill in each voice's status. Skip voices whose status was already set meanwhile, e.g. by
    // selecting one and starting its download.
    for (voice in voicesList) {
      val status = speechSynthesizer?.checkStatus(voice)?.status ?: FeatureStatus.UNAVAILABLE
      if (voice.name !in voiceStatuses) {
        setVoiceStatus(voice, status)
      }
    }
  }

  private fun onVoiceSelected(voice: VoiceInfo) {
    if (voiceSelectionInProgress) {
      return
    }
    selectedVoice = voice
    bindAllVoiceRows()
    updateVoiceSummary()
    statusText.text = getString(R.string.text_selected_voice, voice.name)
    voiceSelectionInProgress = true
    lifecycleScope.launch {
      try {
        checkFeatureStatusAndDownload(voice)
      } finally {
        voiceSelectionInProgress = false
      }
    }
  }

  /** Records [status] for [voice] and refreshes the views showing it. */
  private fun setVoiceStatus(voice: VoiceInfo, status: Int) {
    voiceStatuses[voice.name] = status
    val position = voicesList.indexOfFirst { it.name == voice.name }
    if (position >= 0 && position < voicesContainer.childCount) {
      bindVoiceRow(voicesContainer.getChildAt(position), voicesList[position])
    }
    if (voice.name == selectedVoice?.name) {
      updateVoiceSummary()
    }
  }

  private fun updateVoiceSummary() {
    val voice = selectedVoice
    voiceSummary.text =
      if (voice == null) {
        getString(R.string.text_no_voice_selected)
      } else {
        getString(
          R.string.text_voice_summary,
          voice.name,
          voice.locale.toLanguageTag(),
          voiceStatusLabel(voiceStatuses[voice.name]),
        )
      }
  }

  private fun voiceStatusLabel(status: Int?): String =
    getString(
      when (status) {
        FeatureStatus.AVAILABLE -> R.string.text_voice_status_downloaded
        FeatureStatus.DOWNLOADABLE -> R.string.text_voice_status_downloadable
        FeatureStatus.DOWNLOADING -> R.string.text_voice_status_downloading
        FeatureStatus.UNAVAILABLE -> R.string.text_voice_status_unavailable
        else -> R.string.text_voice_status_checking
      }
    )

  private fun stopSpeaking() {
    speechSynthesizer?.stop()
    statusText.text = getString(R.string.text_speech_stopped)
  }

  private fun speakText() {
    val text = inputText.text.toString()
    if (text.isBlank()) {
      Toast.makeText(this, "Input text is empty", Toast.LENGTH_SHORT).show()
      return
    }
    val voiceInfo = selectedVoice
    if (voiceInfo == null) {
      Toast.makeText(this@TextToSpeechActivity, "Please select a voice first", Toast.LENGTH_SHORT)
        .show()
      showVoiceSettings()
      return
    }

    lifecycleScope.launch {
      val status = speechSynthesizer?.checkStatus(voiceInfo)?.status ?: FeatureStatus.UNAVAILABLE
      setVoiceStatus(voiceInfo, status)
      when (status) {
        FeatureStatus.AVAILABLE -> {
          inputText.setText("")
          statusText.text = getString(R.string.text_speaking, text)
          performSynthesis(text, voiceInfo)
        }
        FeatureStatus.DOWNLOADABLE -> {
          Toast.makeText(
              this@TextToSpeechActivity,
              getString(R.string.toast_voice_not_downloaded),
              Toast.LENGTH_LONG,
            )
            .show()
          startVoiceDownload(voiceInfo)
        }
        FeatureStatus.DOWNLOADING -> {
          Toast.makeText(
              this@TextToSpeechActivity,
              getString(R.string.toast_voice_downloading),
              Toast.LENGTH_SHORT,
            )
            .show()
          if (downloadJob == null || downloadJob?.isActive != true) {
            startVoiceDownload(voiceInfo)
          }
        }
        FeatureStatus.UNAVAILABLE -> {
          if (fallbackSwitch.isChecked) {
            Toast.makeText(
                this@TextToSpeechActivity,
                getString(R.string.text_voice_fallback_toast),
                Toast.LENGTH_SHORT,
              )
              .show()
            inputText.setText("")
            statusText.text = getString(R.string.text_speaking, text)
            performSynthesis(text, voiceInfo)
          } else {
            Toast.makeText(
                this@TextToSpeechActivity,
                getString(R.string.toast_voice_unavailable),
                Toast.LENGTH_LONG,
              )
              .show()
            statusText.text = getString(R.string.text_voice_unavailable_status)
          }
        }
      }
    }
  }

  private suspend fun performSynthesis(text: String, voiceInfo: VoiceInfo) {
    val request =
      SpeechSynthesizerRequest(
        input = SpeechSynthesizerRequest.Input.Text(text, voiceInfo),
        audioAttributes =
          AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build(),
        queueMode = SpeechSynthesizerRequest.QueueMode.QUEUE_FLUSH,
      )
    showSpokenText(text)
    speechSynthesizer?.synthesize(request)?.collect { response ->
      when (response) {
        is SpeechSynthesizerResponse.StatusUpdate -> {
          Log.i(TAG, "Synthesis status update: ${response.status}")
          if (response.status != SpeechSynthesizerResponse.Status.START) {
            showSpokenText(text) // Clear the word highlight.
          }
        }
        is SpeechSynthesizerResponse.AudioAvailable -> {
          Log.i(TAG, "Audio chunk available: ${response.audio.size} bytes")
        }
        is SpeechSynthesizerResponse.Error -> {
          Log.e(TAG, "Synthesis error occurred: ${response.errorCode}")
          val errorMessage =
            when (response.errorCode) {
              TextToSpeech.ERROR_NOT_INSTALLED_YET ->
                "Synthesis error: Voice model not installed on device (-9)"
              TextToSpeech.ERROR_SERVICE -> "Synthesis error: TTS service error (-1)"
              TextToSpeech.ERROR_NETWORK -> "Synthesis error: Network error (-2)"
              TextToSpeech.ERROR_INVALID_REQUEST -> "Synthesis error: Invalid request (-8)"
              else -> getString(R.string.text_synthesis_error, response.errorCode)
            }
          Toast.makeText(this@TextToSpeechActivity, errorMessage, Toast.LENGTH_LONG).show()
          statusText.text = errorMessage
        }
        is SpeechSynthesizerResponse.RangeStart -> {
          Log.i(TAG, "Speaking range [${response.start}, ${response.end})")
          if (highlightSwitch.isChecked) {
            showSpokenText(text, highlightStart = response.start, highlightEnd = response.end)
          }
        }
      }
    }
  }

  /**
   * Shows the text being spoken in the "Now speaking" card. If a range is given, highlights it
   * (start inclusive, end exclusive) and scrolls it into view. The range comes from
   * [SpeechSynthesizerResponse.RangeStart], which indexes into the request text.
   */
  private fun showSpokenText(text: String, highlightStart: Int = -1, highlightEnd: Int = -1) {
    val spannable = SpannableString(text)
    if (highlightStart in 0..<highlightEnd && highlightEnd <= text.length) {
      spannable.setSpan(
        BackgroundColorSpan(ContextCompat.getColor(this, R.color.teal_200)),
        highlightStart,
        highlightEnd,
        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
      )
    }
    spokenText.text = spannable
    if (spokenTextCard.visibility != View.VISIBLE) {
      spokenTextCard.visibility = View.VISIBLE
      spokenTextScroll.scrollTo(0, 0)
    }
    if (highlightStart >= 0) {
      // Wait for layout so the line positions reflect the new text.
      spokenText.post { scrollToSpokenOffset(highlightStart) }
    }
  }

  /** Scrolls [spokenTextScroll] so the line containing [offset] in [spokenText] is visible. */
  private fun scrollToSpokenOffset(offset: Int) {
    val layout = spokenText.layout ?: return
    if (offset > spokenText.text.length) {
      return
    }
    val line = layout.getLineForOffset(offset)
    val top = spokenText.totalPaddingTop + layout.getLineTop(line)
    val bottom = spokenText.totalPaddingTop + layout.getLineBottom(line)
    spokenText.requestRectangleOnScreen(Rect(0, top, spokenText.width, bottom))
  }

  private suspend fun checkFeatureStatusAndDownload(voiceInfo: VoiceInfo) {
    val status = speechSynthesizer?.checkStatus(voiceInfo)?.status ?: FeatureStatus.UNAVAILABLE
    setVoiceStatus(voiceInfo, status)
    when (status) {
      FeatureStatus.AVAILABLE -> {
        downloadProgressBar.visibility = View.GONE
        Toast.makeText(this, "Voice is already available.", Toast.LENGTH_SHORT).show()
        statusText.text = getString(R.string.text_voice_ready, voiceInfo.name)
      }
      FeatureStatus.DOWNLOADING -> {
        Toast.makeText(this, getString(R.string.toast_voice_downloading), Toast.LENGTH_SHORT).show()
        startVoiceDownload(voiceInfo)
      }
      FeatureStatus.DOWNLOADABLE -> {
        startVoiceDownload(voiceInfo)
      }
      FeatureStatus.UNAVAILABLE -> {
        downloadProgressBar.visibility = View.GONE
        Toast.makeText(this, getString(R.string.toast_voice_unavailable), Toast.LENGTH_LONG).show()
        statusText.text = getString(R.string.text_voice_unavailable_status)
      }
    }
  }

  private fun startVoiceDownload(voiceInfo: VoiceInfo) {
    downloadJob?.cancel()
    downloadJob = lifecycleScope.launch {
      setVoiceStatus(voiceInfo, FeatureStatus.DOWNLOADING)
      downloadProgressBar.visibility = View.VISIBLE
      downloadProgressBar.isIndeterminate = true
      statusText.text = getString(R.string.text_download_started)
      var downloadTotalSize: Long = 0

      speechSynthesizer?.download(voiceInfo)?.collect { downloadStatus ->
        when (downloadStatus) {
          is DownloadStatus.DownloadStarted -> {
            downloadTotalSize = downloadStatus.bytesToDownload
            if (downloadTotalSize > 0) {
              downloadProgressBar.isIndeterminate = false
              downloadProgressBar.max = 100
              downloadProgressBar.progress = 0
            }
            Toast.makeText(
                this@TextToSpeechActivity,
                getString(R.string.text_download_started),
                Toast.LENGTH_SHORT,
              )
              .show()
            statusText.text = formatDownloadProgress(0, downloadTotalSize)
          }
          is DownloadStatus.DownloadProgress -> {
            if (downloadTotalSize > 0) {
              downloadProgressBar.isIndeterminate = false
              downloadProgressBar.max = 100
              val percent =
                ((downloadStatus.totalBytesDownloaded.toDouble() / downloadTotalSize) * 100).toInt()
              downloadProgressBar.progress = percent.coerceIn(0, 100)
            }
            statusText.text =
              formatDownloadProgress(downloadStatus.totalBytesDownloaded, downloadTotalSize)
          }
          is DownloadStatus.DownloadFailed -> {
            downloadProgressBar.visibility = View.GONE
            setVoiceStatus(voiceInfo, FeatureStatus.DOWNLOADABLE)
            Toast.makeText(
                this@TextToSpeechActivity,
                "Download failed: ${downloadStatus.e.message}",
                Toast.LENGTH_LONG,
              )
              .show()
            statusText.text = getString(R.string.text_download_failed)
          }
          is DownloadStatus.DownloadCompleted -> {
            downloadProgressBar.isIndeterminate = false
            downloadProgressBar.progress = 100
            downloadProgressBar.visibility = View.GONE
            setVoiceStatus(voiceInfo, FeatureStatus.AVAILABLE)
            Toast.makeText(
                this@TextToSpeechActivity,
                "Download completed! Voice is ready.",
                Toast.LENGTH_SHORT,
              )
              .show()
            statusText.text = getString(R.string.text_voice_ready, voiceInfo.name)
          }
        }
      }
    }
  }

  private fun formatDownloadProgress(downloadedBytes: Long, totalBytes: Long): String {
    val decimalFormat = DecimalFormat("#.#")
    val downloadedMB = downloadedBytes.toDouble() / (1024 * 1024)
    val totalMB = totalBytes.toDouble() / (1024 * 1024)
    val percentStr =
      if (totalBytes > 0) {
        val pct = ((downloadedBytes.toDouble() / totalBytes) * 100).toInt().coerceIn(0, 100)
        " ($pct%)"
      } else {
        ""
      }
    return getString(
      R.string.text_downloading_voice,
      decimalFormat.format(downloadedMB),
      decimalFormat.format(totalMB),
    ) + percentStr
  }

  private fun playEarcon() {
    val selectedEarcon = earconSpinner.text.toString()
    if (selectedEarcon.isEmpty() || !earconsMap.containsKey(selectedEarcon)) {
      Toast.makeText(this, "Please select a valid earcon", Toast.LENGTH_SHORT).show()
      return
    }
    statusText.text = getString(R.string.text_playing_earcon)
    lifecycleScope.launch {
      val request =
        SpeechSynthesizerRequest(
          input = SpeechSynthesizerRequest.Input.Earcon(selectedEarcon),
          audioAttributes =
            AudioAttributes.Builder()
              .setUsage(AudioAttributes.USAGE_MEDIA)
              .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
              .build(),
          queueMode = SpeechSynthesizerRequest.QueueMode.QUEUE_FLUSH,
        )
      speechSynthesizer?.synthesize(request)?.collect { response ->
        when (response) {
          is SpeechSynthesizerResponse.StatusUpdate -> {
            Log.i(TAG, "Earcon status update: ${response.status}")
            statusText.text = getString(R.string.text_earcon_status, response.status)
          }
          is SpeechSynthesizerResponse.AudioAvailable -> {}
          is SpeechSynthesizerResponse.Error -> {
            Log.e(TAG, "Earcon error occurred: ${response.errorCode}")
            Toast.makeText(
                this@TextToSpeechActivity,
                getString(R.string.text_earcon_error_toast, response.errorCode),
                Toast.LENGTH_SHORT,
              )
              .show()
            statusText.text = getString(R.string.text_earcon_error, response.errorCode)
          }
          // Earcons have no text, so they never report a range.
          is SpeechSynthesizerResponse.RangeStart -> {}
        }
      }
    }
  }

  private fun setButtonsEnabled(enabled: Boolean) {
    speakButton.isEnabled = enabled
    stopButton.isEnabled = enabled
    playEarconButton.isEnabled = enabled
    localeSpinner.isEnabled = enabled
    fallbackSwitch.isEnabled = enabled
  }

  private suspend fun loadEarconsAsync(): Map<String, Uri> =
    withContext(Dispatchers.IO) {
      val jingleUri = "android.resource://$packageName/raw/jingle".toUri()
      mapOf("jingle" to jingleUri)
    }

  private fun setupEarconSpinner() {
    val earconAdapter =
      ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, earconsMap.keys.toList())
    earconSpinner.setAdapter(earconAdapter)
    if (earconsMap.isNotEmpty()) {
      earconSpinner.setText(earconAdapter.getItem(0), false)
    }
  }

  private fun initSpeechSynthesizer(voiceFallbackEnabled: Boolean = true) {
    downloadJob?.cancel()
    downloadJob = null
    downloadProgressBar.visibility = View.GONE
    speechSynthesizer?.close()
    speechSynthesizer =
      SpeechSynthesis.getClient(
        speechSynthesizerOptions(currentLocale) {
          setVoiceFallbackEnabled(voiceFallbackEnabled)
          for ((name, uri) in earconsMap) {
            addEarcon(name, uri)
          }
        }
      )
  }

  /** Rebuilds the voice list in the settings sheet from [voicesList]. */
  private fun showVoiceRows() {
    voicesContainer.removeAllViews()
    for (voice in voicesList) {
      val row = layoutInflater.inflate(R.layout.item_voice, voicesContainer, false)
      row.setOnClickListener { onVoiceSelected(voice) }
      bindVoiceRow(row, voice)
      voicesContainer.addView(row)
    }
    voicesEmptyText.visibility = if (voicesList.isEmpty()) View.VISIBLE else View.GONE
  }

  private fun bindAllVoiceRows() {
    for (i in 0 until minOf(voicesList.size, voicesContainer.childCount)) {
      bindVoiceRow(voicesContainer.getChildAt(i), voicesList[i])
    }
  }

  /** Shows [voice]'s name, status and whether it is selected in [row]. */
  private fun bindVoiceRow(row: View, voice: VoiceInfo) {
    row.findViewById<TextView>(R.id.voice_name).text = voice.name
    row.findViewById<TextView>(R.id.voice_status).text = voiceStatusLabel(voiceStatuses[voice.name])
    row.findViewById<RadioButton>(R.id.voice_selected).isChecked = voice.name == selectedVoice?.name
  }

  companion object {
    private const val TAG = "TextToSpeechActivity"
  }
}
