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
package com.google.mlkit.genai.demo.kotlin

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.decision.BooleanQuestion
import com.google.mlkit.genai.decision.BooleanResult
import com.google.mlkit.genai.decision.ChoiceQuestion
import com.google.mlkit.genai.decision.ChoiceResult
import com.google.mlkit.genai.decision.Content
import com.google.mlkit.genai.decision.DecisionMaker
import com.google.mlkit.genai.decision.DecisionMaking
import com.google.mlkit.genai.decision.DecisionRequest
import com.google.mlkit.genai.decision.DecisionResponse
import com.google.mlkit.genai.decision.ImagePart
import com.google.mlkit.genai.decision.Part
import com.google.mlkit.genai.decision.Question
import com.google.mlkit.genai.decision.ScoreQuestion
import com.google.mlkit.genai.decision.ScoreResult
import com.google.mlkit.genai.decision.TextPart
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Demonstrates the ML Kit GenAI Decisions API: asks boolean, choice and score questions about a
 * text (and optionally an image) state and shows the calibrated probabilities of every answer.
 */
class DecisionActivity : ComponentActivity() {

  private val decisionMaker: DecisionMaker by lazy { DecisionMaking.getClient() }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      MaterialTheme(colorScheme = darkColorScheme()) {
        DecisionScreen(decisionMaker = decisionMaker, onBack = { finish() })
      }
    }
  }

  override fun onDestroy() {
    decisionMaker.close()
    super.onDestroy()
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DecisionScreen(decisionMaker: DecisionMaker, onBack: () -> Unit) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()

  var featureStatus by remember { mutableStateOf<Int?>(null) }
  var statusMessage by remember { mutableStateOf("Checking feature status…") }
  var isBusy by remember { mutableStateOf(false) }

  var stateText by remember { mutableStateOf(DEFAULT_STATE) }
  var image by remember { mutableStateOf<Bitmap?>(null) }

  var booleanEnabled by remember { mutableStateOf(true) }
  var booleanQuestion by remember { mutableStateOf(DEFAULT_BOOLEAN_QUESTION) }
  var choiceEnabled by remember { mutableStateOf(true) }
  var choiceQuestion by remember { mutableStateOf(DEFAULT_CHOICE_QUESTION) }
  var choiceOptions by remember { mutableStateOf(DEFAULT_CHOICE_OPTIONS) }
  var scoreEnabled by remember { mutableStateOf(true) }
  var scoreQuestion by remember { mutableStateOf(DEFAULT_SCORE_QUESTION) }
  var scoreLevels by remember { mutableStateOf(DEFAULT_SCORE_LEVELS) }

  var response by remember { mutableStateOf<DecisionResponse?>(null) }
  var request by remember { mutableStateOf<DecisionRequest?>(null) }
  var latencyMs by remember { mutableStateOf<Long?>(null) }
  var error by remember { mutableStateOf<String?>(null) }

  suspend fun refreshStatus() {
    try {
      val status = decisionMaker.checkStatus()
      featureStatus = status
      statusMessage = "Feature status: ${statusName(status)}"
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "checkStatus() failed", e)
      statusMessage = "Feature status check failed: ${e.message}"
    }
  }

  LaunchedEffect(Unit) { refreshStatus() }

  val imagePicker =
    rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
      if (uri != null) {
        scope.launch {
          try {
            val bitmap =
              withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
              }
            if (bitmap == null) {
              error = "Failed to decode the selected image."
            } else {
              image = bitmap
              error = null
            }
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            Log.e(TAG, "Failed to load image $uri", e)
            error = "Failed to load image: ${e.message}"
          }
        }
      }
    }

  fun download() {
    error = null
    isBusy = true
    scope.launch {
      try {
        decisionMaker.download().collect { status ->
          when (status) {
            is DownloadStatus.DownloadStarted ->
              statusMessage = "Downloading ${status.bytesToDownload} bytes…"
            is DownloadStatus.DownloadProgress ->
              statusMessage = "Downloaded ${status.totalBytesDownloaded} bytes…"
            is DownloadStatus.DownloadCompleted -> statusMessage = "Download completed"
            // Reported via `error` because refreshStatus() below overwrites statusMessage.
            is DownloadStatus.DownloadFailed -> error = "Download failed: ${status.e.message}"
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "download() failed", e)
        error = "Download failed: ${e.message}"
      } finally {
        isBusy = false
      }
      refreshStatus()
    }
  }

  fun decide() {
    error = null
    val questions =
      try {
        buildQuestions(
          booleanQuestion.takeIf { booleanEnabled },
          choiceQuestion.takeIf { choiceEnabled },
          choiceOptions,
          scoreQuestion.takeIf { scoreEnabled },
          scoreLevels,
        )
      } catch (e: IllegalArgumentException) {
        error = e.message
        return
      }
    if (questions.isEmpty()) {
      error = "Enable at least one question."
      return
    }
    val parts =
      buildList<Part> {
        if (stateText.isNotBlank()) add(TextPart(stateText))
        image?.let { add(ImagePart(it)) }
      }
    if (parts.isEmpty()) {
      error = "Enter some text or pick an image."
      return
    }
    val decisionRequest = DecisionRequest(Content(parts), questions)
    isBusy = true
    scope.launch {
      try {
        val startNanos = System.nanoTime()
        val decisionResponse = decisionMaker.decide(decisionRequest)
        latencyMs = (System.nanoTime() - startNanos) / 1_000_000
        request = decisionRequest
        response = decisionResponse
        Log.i(TAG, "decide() returned in $latencyMs ms: $decisionResponse")
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "decide() failed", e)
        response = null
        error = "Decision failed: ${e.message}"
      } finally {
        isBusy = false
      }
      refreshStatus()
    }
  }

  Scaffold(
    topBar = {
      TopAppBar(
        title = { Text("Decisions API") },
        navigationIcon = {
          IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
          }
        },
      )
    }
  ) { innerPadding ->
    Column(
      modifier =
        Modifier.fillMaxSize()
          .padding(innerPadding)
          .imePadding()
          .verticalScroll(rememberScrollState())
          .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(statusMessage, modifier = Modifier.weight(1f))
        if (
          featureStatus == FeatureStatus.DOWNLOADABLE || featureStatus == FeatureStatus.DOWNLOADING
        ) {
          OutlinedButton(onClick = ::download, enabled = !isBusy) { Text("Download") }
        }
      }

      SectionTitle("State")
      OutlinedTextField(
        value = stateText,
        onValueChange = { stateText = it },
        label = { Text("Text") },
        modifier = Modifier.fillMaxWidth(),
        minLines = 2,
      )
      Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = { imagePicker.launch("image/*") }) {
          Text(if (image == null) "Add image" else "Change image")
        }
        if (image != null) {
          Spacer(Modifier.width(8.dp))
          OutlinedButton(onClick = { image = null }) { Text("Remove image") }
        }
      }
      image?.let {
        Image(
          bitmap = it.asImageBitmap(),
          contentDescription = "State image",
          modifier = Modifier.fillMaxWidth().height(160.dp),
        )
      }

      QuestionCard("Boolean question", booleanEnabled, { booleanEnabled = it }) {
        OutlinedTextField(
          value = booleanQuestion,
          onValueChange = { booleanQuestion = it },
          label = { Text("Proposition") },
          modifier = Modifier.fillMaxWidth(),
        )
      }
      QuestionCard("Choice question", choiceEnabled, { choiceEnabled = it }) {
        OutlinedTextField(
          value = choiceQuestion,
          onValueChange = { choiceQuestion = it },
          label = { Text("Question") },
          modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
          value = choiceOptions,
          onValueChange = { choiceOptions = it },
          label = { Text("Options (comma separated, 2–${ChoiceQuestion.MAX_OPTIONS})") },
          modifier = Modifier.fillMaxWidth(),
        )
      }
      QuestionCard("Score question", scoreEnabled, { scoreEnabled = it }) {
        OutlinedTextField(
          value = scoreQuestion,
          onValueChange = { scoreQuestion = it },
          label = { Text("Rubric") },
          modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
          value = scoreLevels,
          onValueChange = { scoreLevels = it },
          label = { Text("Levels, lowest first (comma separated, 2–${ScoreQuestion.MAX_LEVELS})") },
          modifier = Modifier.fillMaxWidth(),
        )
      }

      Button(
        onClick = ::decide,
        enabled = !isBusy && featureStatus == FeatureStatus.AVAILABLE,
        modifier = Modifier.fillMaxWidth(),
      ) {
        Text(if (isBusy) "Running…" else "Decide")
      }

      error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

      val currentRequest = request
      val currentResponse = response
      if (currentRequest != null && currentResponse != null) {
        SectionTitle("Results" + (latencyMs?.let { " ($it ms)" } ?: ""))
        currentResponse.results.forEachIndexed { index, result ->
          val question = currentRequest.questions[index]
          Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
              Text(question.question, fontWeight = FontWeight.Bold)
              when (result) {
                is BooleanResult -> {
                  Text("Answer: ${result.value}")
                  ProbabilityRow("true", result.probabilityTrue)
                  ProbabilityRow("false", 1f - result.probabilityTrue)
                }
                is ChoiceResult -> {
                  Text("Answer: ${result.selectedLabel}")
                  result.probabilities.forEach { (label, p) -> ProbabilityRow(label, p) }
                }
                is ScoreResult -> {
                  val levels = (question as ScoreQuestion).levels
                  Text(
                    "Answer: ${levels[result.mostLikelyLevel].description} " +
                      "(score ${format(result.score)} of ${levels.size - 1})"
                  )
                  result.probabilities.forEachIndexed { level, p ->
                    ProbabilityRow(levels[level].description, p)
                  }
                }
                else -> Text(result.toString())
              }
              Text(
                "Confidence: ${format(result.confidence)}",
                style = MaterialTheme.typography.bodySmall,
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun SectionTitle(title: String) {
  Text(title, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun QuestionCard(
  title: String,
  enabled: Boolean,
  onEnabledChange: (Boolean) -> Unit,
  content: @Composable () -> Unit,
) {
  Card(modifier = Modifier.fillMaxWidth()) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold)
        Switch(checked = enabled, onCheckedChange = onEnabledChange)
      }
      if (enabled) content()
    }
  }
}

@Composable
private fun ProbabilityRow(label: String, probability: Float) {
  Row(verticalAlignment = Alignment.CenterVertically) {
    Text(label, modifier = Modifier.width(140.dp), style = MaterialTheme.typography.bodySmall)
    LinearProgressIndicator(progress = { probability }, modifier = Modifier.weight(1f))
    Spacer(Modifier.width(8.dp))
    Text(format(probability), style = MaterialTheme.typography.bodySmall)
  }
}

/**
 * Builds the enabled questions.
 *
 * @throws IllegalArgumentException if a question is malformed, e.g. a choice question with fewer
 *   than 2 options.
 */
private fun buildQuestions(
  booleanQuestion: String?,
  choiceQuestion: String?,
  choiceOptions: String,
  scoreQuestion: String?,
  scoreLevels: String,
): List<Question> = buildList {
  if (booleanQuestion != null) add(BooleanQuestion(id = "boolean", question = booleanQuestion))
  if (choiceQuestion != null) {
    add(
      ChoiceQuestion(
        id = "choice",
        question = choiceQuestion,
        options = splitList(choiceOptions).map { ChoiceQuestion.Option(it) },
      )
    )
  }
  if (scoreQuestion != null) {
    add(
      ScoreQuestion(
        id = "score",
        question = scoreQuestion,
        levels = splitList(scoreLevels).map { ScoreQuestion.Level(it) },
      )
    )
  }
}

private fun splitList(text: String): List<String> =
  text.split(",").map { it.trim() }.filter { it.isNotEmpty() }

private fun format(value: Float): String = String.format(Locale.ROOT, "%.3f", value)

private fun statusName(status: Int): String =
  when (status) {
    FeatureStatus.UNAVAILABLE -> "UNAVAILABLE"
    FeatureStatus.DOWNLOADABLE -> "DOWNLOADABLE"
    FeatureStatus.DOWNLOADING -> "DOWNLOADING"
    FeatureStatus.AVAILABLE -> "AVAILABLE"
    else -> "UNKNOWN ($status)"
  }

private const val TAG = "DecisionActivity"
private const val DEFAULT_STATE =
  "My bike broke down on the way to the stadium before the big match"
private const val DEFAULT_BOOLEAN_QUESTION = "The text expresses a positive sentiment."
private const val DEFAULT_CHOICE_QUESTION = "What is the main topic of the text?"
private const val DEFAULT_CHOICE_OPTIONS = "Technology, Sports, Food, Travel, Other"
private const val DEFAULT_SCORE_QUESTION = "How urgent is the text?"
private const val DEFAULT_SCORE_LEVELS = "Not urgent, Somewhat urgent, Very urgent"
