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
package com.google.mlkit.genai.demo.kotlin.repository

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.core.content.edit
import com.google.mlkit.genai.agent.Agent
import com.google.mlkit.genai.agent.AgentCompactionConfig
import com.google.mlkit.genai.agent.AgentEvent
import com.google.mlkit.genai.agent.AgentRunner
import com.google.mlkit.genai.agent.AgentSessionStore
import com.google.mlkit.genai.agent.AgentTool
import com.google.mlkit.genai.agent.AppFunctionAgentTools
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.ExperimentalGenAiApi
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.demo.kotlin.AgentDemoDataStore
import com.google.mlkit.genai.demo.kotlin.HitlConfirmationTool
import com.google.mlkit.genai.prompt.Content
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Configures how the demo's [Agent] discovers and registers Android `@AppFunction` tools. */
enum class AgentToolMode(val displayName: String, val subtitle: String) {
  /** Uses `Agent.Builder.enableAppFunctions(true)` for automatic in-app tool discovery. */
  FAST_PATH_ALL(
    displayName = "Fast Path (enableAppFunctions)",
    subtitle = "Auto-discovers and executes all in-app @AppFunction tools",
  ),

  /** Uses `Agent.Builder.addAppFunctionIds(...)` to scope the agent to specific function IDs. */
  FAST_PATH_SCOPED(
    displayName = "Scoped Fast Path (addAppFunctionIds)",
    subtitle = "Restricts agent to selected @AppFunction IDs",
  ),

  /**
   * Uses `AppFunctionAgentTools.discover(context)` and wraps sensitive tools with
   * [HitlConfirmationTool] before calling `Agent.Builder.addTools(...)`.
   */
  ADVANCED_HITL(
    displayName = "Advanced HITL (discover + Decorator)",
    subtitle = "Discovers tools and gates sensitive actions on user confirmation",
  ),

  /** Disables tools so the agent operates in pure conversational mode. */
  DISABLED(
    displayName = "No Tools (Chat Only)",
    subtitle = "Conversational agent without tool execution",
  ),
}

/** Configures how the demo's [Agent] compacts multi-turn conversation history. */
enum class HistoryCompactionMode(
  val displayName: String,
  val shortLabel: String,
  val subtitle: String,
) {
  /** Leaves [Agent.Builder.setCompactionConfig] unset (`null`) so full history is retained. */
  NONE(
    displayName = "Off (Full History)",
    shortLabel = "Off",
    subtitle = "Retains all conversation turns without compaction",
  ),

  /**
   * Uses [AgentCompactionConfig.Strategy.SUMMARIZATION] to summarize older turns via an LLM call.
   */
  SUMMARIZATION(
    displayName = "Summarization (LLM)",
    shortLabel = "Summarization",
    subtitle = "Summarizes older turns via AgentCompactionConfig.Strategy.SUMMARIZATION",
  ),

  /**
   * Uses [AgentCompactionConfig.Strategy.SLIDING_WINDOW] to evict older turns without an LLM call.
   */
  SLIDING_WINDOW(
    displayName = "Sliding Window (Eviction)",
    shortLabel = "Sliding Window",
    subtitle = "Evicts older turns via AgentCompactionConfig.Strategy.SLIDING_WINDOW",
  ),
}

/** Selects the trigger factory used to construct [AgentCompactionConfig]. */
enum class HistoryCompactionTrigger(
  val displayName: String,
  val shortLabel: String,
  val subtitle: String,
) {
  /** Uses [AgentCompactionConfig.withTurnInterval]. */
  TURN_INTERVAL(
    displayName = "Turn-Based (withTurnInterval)",
    shortLabel = "Turn-Based",
    subtitle = "Compacts after N completed user turns",
  ),

  /** Uses [AgentCompactionConfig.withTokenThreshold]. */
  TOKEN_THRESHOLD(
    displayName = "Token-Based (withTokenThreshold)",
    shortLabel = "Token-Based",
    subtitle = "Compacts before inference when prompt tokens reach threshold",
  ),
}

/**
 * Immutable configuration snapshot used to construct [Agent] and [AgentRunner] instances.
 *
 * @property agentName Name passed to [Agent.Builder.setName].
 * @property instructions System instructions passed to [Agent.Builder.setInstructions].
 * @property maxTurns Maximum reasoning/tool-calling turns per request
 *   ([Agent.Builder.setMaxTurns]).
 * @property toolMode How `@AppFunction` tools are registered on the [Agent].
 * @property scopedFunctionIds Function IDs enabled when [toolMode] is
 *   [AgentToolMode.FAST_PATH_SCOPED].
 * @property hitlToolNames Tool names wrapped with [HitlConfirmationTool] when [toolMode] is
 *   [AgentToolMode.ADVANCED_HITL].
 * @property enableSessionPersistence Whether to attach an [AgentSessionStore] via
 *   [Agent.Builder.setSessionStore].
 * @property historyCompactionMode History compaction strategy mode passed to
 *   [Agent.Builder.setCompactionConfig].
 * @property compactionTrigger Trigger type (turn-based or token-based) for history compaction.
 * @property compactionInterval Completed user turns before compaction when [compactionTrigger] is
 *   [HistoryCompactionTrigger.TURN_INTERVAL].
 * @property compactionOverlapSize Prior compacted turns included as context when
 *   [compactionTrigger] is [HistoryCompactionTrigger.TURN_INTERVAL].
 * @property tokenThreshold Prompt token threshold when [compactionTrigger] is
 *   [HistoryCompactionTrigger.TOKEN_THRESHOLD].
 * @property eventRetentionSize Uncompacted events retained when [compactionTrigger] is
 *   [HistoryCompactionTrigger.TOKEN_THRESHOLD].
 * @property temperature Optional sampling temperature passed to [AgentRunner].
 * @property topK Optional top-K sampling parameter passed to [AgentRunner].
 * @property maxOutputTokens Optional max output tokens passed to [AgentRunner].
 */
data class AgentConfig(
  val agentName: String = DEFAULT_AGENT_NAME,
  val instructions: String = DEFAULT_INSTRUCTIONS,
  val maxTurns: Int = DEFAULT_MAX_TURNS,
  val toolMode: AgentToolMode = AgentToolMode.FAST_PATH_ALL,
  val scopedFunctionIds: List<String> = AgentDemoDataStore.BUILT_IN_FUNCTION_IDS,
  val hitlToolNames: Set<String> = setOf("transferFunds", "withdrawFunds", "setDeviceLight"),
  val enableSessionPersistence: Boolean = true,
  val historyCompactionMode: HistoryCompactionMode = HistoryCompactionMode.NONE,
  val compactionTrigger: HistoryCompactionTrigger = HistoryCompactionTrigger.TURN_INTERVAL,
  val compactionInterval: Int = DEFAULT_COMPACTION_INTERVAL,
  val compactionOverlapSize: Int = DEFAULT_COMPACTION_OVERLAP_SIZE,
  val tokenThreshold: Int = DEFAULT_TOKEN_THRESHOLD,
  val eventRetentionSize: Int = DEFAULT_EVENT_RETENTION_SIZE,
  val temperature: Float? = null,
  val topK: Int? = null,
  val maxOutputTokens: Int? = null,
) {
  /**
   * Returns the effective system instructions for the selected [toolMode].
   *
   * When tools are disabled ([AgentToolMode.DISABLED]) and the user has not customized
   * [instructions], uses concise chat-only instructions so the on-device model answers only the
   * latest user prompt instead of repeating earlier turn answers.
   */
  fun effectiveInstructions(): String {
    return if (toolMode == AgentToolMode.DISABLED && instructions == DEFAULT_INSTRUCTIONS) {
      DEFAULT_CHAT_ONLY_INSTRUCTIONS
    } else {
      instructions
    }
  }

  /** Converts this [AgentConfig] to an [AgentCompactionConfig], or `null` when disabled. */
  fun toCompactionConfig(): AgentCompactionConfig? {
    val strategy =
      when (historyCompactionMode) {
        HistoryCompactionMode.NONE -> return null
        HistoryCompactionMode.SUMMARIZATION -> AgentCompactionConfig.Strategy.SUMMARIZATION
        HistoryCompactionMode.SLIDING_WINDOW -> AgentCompactionConfig.Strategy.SLIDING_WINDOW
      }
    return when (compactionTrigger) {
      HistoryCompactionTrigger.TURN_INTERVAL -> {
        val interval = compactionInterval.coerceAtLeast(1)
        val overlap =
          if (historyCompactionMode == HistoryCompactionMode.SLIDING_WINDOW) {
            compactionOverlapSize.coerceIn(0, (interval - 1).coerceAtLeast(0))
          } else {
            compactionOverlapSize.coerceAtLeast(0)
          }
        AgentCompactionConfig.withTurnInterval(
          compactionInterval = interval,
          overlapSize = overlap,
          strategy = strategy,
        )
      }
      HistoryCompactionTrigger.TOKEN_THRESHOLD -> {
        AgentCompactionConfig.withTokenThreshold(
          tokenThreshold = tokenThreshold.coerceAtLeast(1),
          eventRetentionSize = eventRetentionSize.coerceAtLeast(1),
          strategy = strategy,
        )
      }
    }
  }

  companion object {
    const val DEFAULT_AGENT_NAME = "PersonalAssistant"
    const val DEFAULT_MAX_TURNS = 6
    const val DEFAULT_COMPACTION_INTERVAL = 2
    const val DEFAULT_COMPACTION_OVERLAP_SIZE = 0
    const val DEFAULT_TOKEN_THRESHOLD = 250
    const val DEFAULT_EVENT_RETENTION_SIZE = 4
    const val DEFAULT_INSTRUCTIONS =
      "You are a helpful on-device personal assistant. Use available tools to create and list " +
        "notes, schedule and list reminders, control smart home lights, and check balances or " +
        "record deposits, withdrawals, and transfers for bank accounts when requested by the " +
        "user. Always summarize the tool results clearly."
    const val DEFAULT_CHAT_ONLY_INSTRUCTIONS =
      "You are a helpful, concise on-device personal assistant. Answer only the user's latest " +
        "message directly without repeating previous answers."
  }
}

/**
 * Lightweight `SharedPreferences`-backed [AgentSessionStore] implementation demonstrating
 * bring-your-own-storage conversation persistence across activity recreation and app restarts.
 */
class SharedPreferencesAgentSessionStore(context: Context) : AgentSessionStore {

  private val prefs =
    (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private val lock = Any()

  override suspend fun read(sessionId: String): String? =
    withContext(Dispatchers.IO) {
      synchronized(lock) { prefs.getString("$KEY_PREFIX$sessionId", null) }
    }

  override suspend fun write(sessionId: String, serializedSession: String) =
    withContext(Dispatchers.IO) {
      synchronized(lock) {
        val currentIds = readOrderedIdsLocked().toMutableList()
        if (!currentIds.contains(sessionId)) {
          currentIds.add(sessionId)
        }
        prefs.edit(commit = true) {
          putString("$KEY_PREFIX$sessionId", serializedSession)
          putString(KEY_SESSION_IDS, JSONArray(currentIds).toString())
        }
      }
    }

  override suspend fun delete(sessionId: String) =
    withContext(Dispatchers.IO) {
      synchronized(lock) {
        val currentIds = readOrderedIdsLocked().filterNot { it == sessionId }
        prefs.edit(commit = true) {
          remove("$KEY_PREFIX$sessionId")
          putString(KEY_SESSION_IDS, JSONArray(currentIds).toString())
        }
      }
    }

  override suspend fun clear() =
    withContext(Dispatchers.IO) {
      synchronized(lock) {
        prefs.edit(commit = true) {
          remove(KEY_SESSION_IDS)
          for (key in prefs.all.keys) {
            if (key.startsWith(KEY_PREFIX)) {
              remove(key)
            }
          }
        }
      }
    }

  /**
   * Persists the active [AgentConfig] mode and history compaction settings so Activity recreation
   * or app restarts preserve the runner configuration alongside persisted sessions.
   */
  fun saveAgentConfig(config: AgentConfig) {
    synchronized(lock) {
      prefs.edit(commit = true) {
        putBoolean(KEY_PERSISTENCE_ENABLED, config.enableSessionPersistence)
        putString(KEY_TOOL_MODE, config.toolMode.name)
        putString(KEY_COMPACTION_MODE, config.historyCompactionMode.name)
        putString(KEY_COMPACTION_TRIGGER, config.compactionTrigger.name)
        putInt(KEY_COMPACTION_INTERVAL, config.compactionInterval)
        putInt(KEY_COMPACTION_OVERLAP_SIZE, config.compactionOverlapSize)
        putInt(KEY_TOKEN_THRESHOLD, config.tokenThreshold)
        putInt(KEY_EVENT_RETENTION_SIZE, config.eventRetentionSize)
      }
    }
  }

  /** Loads the saved [AgentConfig] preferences, falling back to defaults when unset. */
  fun loadAgentConfig(): AgentConfig =
    synchronized(lock) {
      val toolModeName = prefs.getString(KEY_TOOL_MODE, null)
      val toolMode =
        toolModeName?.let { runCatching { AgentToolMode.valueOf(it) }.getOrNull() }
          ?: AgentToolMode.FAST_PATH_ALL
      val compactionModeName = prefs.getString(KEY_COMPACTION_MODE, null)
      val compactionMode =
        compactionModeName?.let { runCatching { HistoryCompactionMode.valueOf(it) }.getOrNull() }
          ?: HistoryCompactionMode.NONE
      val triggerName = prefs.getString(KEY_COMPACTION_TRIGGER, null)
      val compactionTrigger =
        triggerName?.let { runCatching { HistoryCompactionTrigger.valueOf(it) }.getOrNull() }
          ?: HistoryCompactionTrigger.TURN_INTERVAL
      AgentConfig(
        toolMode = toolMode,
        enableSessionPersistence = prefs.getBoolean(KEY_PERSISTENCE_ENABLED, true),
        historyCompactionMode = compactionMode,
        compactionTrigger = compactionTrigger,
        compactionInterval =
          prefs.getInt(KEY_COMPACTION_INTERVAL, AgentConfig.DEFAULT_COMPACTION_INTERVAL),
        compactionOverlapSize =
          prefs.getInt(KEY_COMPACTION_OVERLAP_SIZE, AgentConfig.DEFAULT_COMPACTION_OVERLAP_SIZE),
        tokenThreshold = prefs.getInt(KEY_TOKEN_THRESHOLD, AgentConfig.DEFAULT_TOKEN_THRESHOLD),
        eventRetentionSize =
          prefs.getInt(KEY_EVENT_RETENTION_SIZE, AgentConfig.DEFAULT_EVENT_RETENTION_SIZE),
      )
    }

  /** Clears saved [AgentConfig] preferences back to their defaults. */
  fun resetSavedAgentConfig() {
    synchronized(lock) {
      prefs.edit(commit = true) {
        remove(KEY_PERSISTENCE_ENABLED)
        remove(KEY_TOOL_MODE)
        remove(KEY_COMPACTION_MODE)
        remove(KEY_COMPACTION_TRIGGER)
        remove(KEY_COMPACTION_INTERVAL)
        remove(KEY_COMPACTION_OVERLAP_SIZE)
        remove(KEY_TOKEN_THRESHOLD)
        remove(KEY_EVENT_RETENTION_SIZE)
      }
    }
  }

  /** Returns the ordered list of session IDs currently persisted in storage. */
  fun getSavedSessionIds(): List<String> = synchronized(lock) { readOrderedIdsLocked() }

  private fun readOrderedIdsLocked(): List<String> {
    val raw = prefs.getString(KEY_SESSION_IDS, null) ?: return emptyList()
    return try {
      val array = JSONArray(raw)
      buildList {
        for (i in 0 until array.length()) {
          val id = array.optString(i).trim()
          if (id.isNotEmpty() && prefs.contains("$KEY_PREFIX$id")) {
            add(id)
          }
        }
      }
    } catch (_: Exception) {
      emptyList()
    }
  }

  companion object {
    private const val PREFS_NAME = "mlkit_genai_agent_demo_session_store"
    private const val KEY_PREFIX = "session_payload_"
    private const val KEY_SESSION_IDS = "__persisted_session_ids__"
    private const val KEY_PERSISTENCE_ENABLED = "__persistence_enabled__"
    private const val KEY_TOOL_MODE = "__agent_tool_mode__"
    private const val KEY_COMPACTION_MODE = "__history_compaction_mode__"
    private const val KEY_COMPACTION_TRIGGER = "__history_compaction_trigger__"
    private const val KEY_COMPACTION_INTERVAL = "__history_compaction_interval__"
    private const val KEY_COMPACTION_OVERLAP_SIZE = "__history_compaction_overlap_size__"
    private const val KEY_TOKEN_THRESHOLD = "__history_token_threshold__"
    private const val KEY_EVENT_RETENTION_SIZE = "__history_event_retention_size__"
  }
}

/**
 * Repository encapsulating [Agent], [AgentRunner], [AppFunctionAgentTools], and underlying
 * [GenerativeModel] lifecycle management for the Agent API demo.
 */
open class AgentRepository(private val context: Context) {

  private val runnerMutex = Mutex()
  private val sessionStore = SharedPreferencesAgentSessionStore(context)
  private var generativeModel: GenerativeModel? = null
  private var agentRunner: AgentRunner? = null
  private var currentConfig: AgentConfig = sessionStore.loadAgentConfig()

  /**
   * Returns the ordered list of persisted session IDs from [SharedPreferencesAgentSessionStore].
   */
  open fun getSavedSessionIds(): List<String> = sessionStore.getSavedSessionIds()

  /** Returns the persisted [AgentConfig] restored across Activity or process restarts. */
  open fun getSavedAgentConfig(): AgentConfig = sessionStore.loadAgentConfig()

  /** Checks the on-device Gemini Nano model availability via [GenerativeModel.checkStatus]. */
  open suspend fun checkModelStatus(): Int {
    return try {
      getOrCreateModel().checkStatus()
    } catch (e: Exception) {
      Log.w(TAG, "Failed to check model status", e)
      FeatureStatus.UNAVAILABLE
    }
  }

  /** Downloads the on-device model if its status is [FeatureStatus.DOWNLOADABLE]. */
  open fun downloadModel(): Flow<DownloadStatus> = flow { emitAll(getOrCreateModel().download()) }

  /** Returns the underlying base model name if available. */
  open suspend fun getBaseModelName(): String {
    return try {
      getOrCreateModel().getBaseModelName()
    } catch (e: Exception) {
      Log.w(TAG, "Failed to get base model name", e)
      "Gemini Nano (On-Device)"
    }
  }

  /** Discovers in-app `@AppFunction` tools via [AppFunctionAgentTools.discover]. */
  open suspend fun discoverTools(functionIds: List<String> = emptyList()): List<AgentTool> {
    val discovered =
      if (functionIds.isEmpty()) {
        AppFunctionAgentTools.discover(context)
      } else {
        AppFunctionAgentTools.discover(context, functionIds)
      }
    return discovered
  }

  /**
   * Builds and returns an [Agent] configured according to [config], optionally wrapping sensitive
   * discovered tools with [HitlConfirmationTool] when in [AgentToolMode.ADVANCED_HITL] mode.
   */
  open suspend fun buildAgent(
    config: AgentConfig,
    onConfirmToolCall: suspend (toolName: String, args: Map<String, Any>) -> Boolean = { _, _ ->
      true
    },
  ): Agent {
    val builder =
      Agent.builder()
        .setName(config.agentName.ifBlank { AgentConfig.DEFAULT_AGENT_NAME })
        .setInstructions(config.effectiveInstructions())
        .setMaxTurns(config.maxTurns.coerceAtLeast(1))
        .setSessionStore(if (config.enableSessionPersistence) sessionStore else null)
        .setCompactionConfig(config.toCompactionConfig())

    when (config.toolMode) {
      AgentToolMode.FAST_PATH_ALL -> {
        builder.enableAppFunctions(true)
      }
      AgentToolMode.FAST_PATH_SCOPED -> {
        if (config.scopedFunctionIds.isNotEmpty()) {
          builder.addAppFunctionIds(config.scopedFunctionIds)
        }
      }
      AgentToolMode.ADVANCED_HITL -> {
        val discovered = discoverTools()
        val decoratedTools = discovered.map { tool ->
          val matchesHitl =
            config.hitlToolNames.any { hitlName ->
              tool.name.equals(hitlName, ignoreCase = true) ||
                tool.name.endsWith("#$hitlName", ignoreCase = true) ||
                tool.name.endsWith("_$hitlName", ignoreCase = true)
            }
          if (matchesHitl) {
            HitlConfirmationTool(delegate = tool, onRequireConfirmation = onConfirmToolCall)
          } else {
            tool
          }
        }
        builder.addTools(decoratedTools)
      }
      AgentToolMode.DISABLED -> {
        builder.enableAppFunctions(false)
      }
    }
    return builder.build()
  }

  /**
   * Rebuilds the active [AgentRunner] with [config] and closes any previously active runner.
   *
   * When [AgentConfig.enableSessionPersistence] is enabled, closing the old runner preserves
   * persisted sessions in [AgentSessionStore] so the new runner lazy-loads them on demand.
   */
  open suspend fun rebuildRunner(
    config: AgentConfig,
    onConfirmToolCall: suspend (toolName: String, args: Map<String, Any>) -> Boolean = { _, _ ->
      true
    },
  ): Agent {
    return runnerMutex.withLock {
      currentConfig = config
      withContext(Dispatchers.IO) { sessionStore.saveAgentConfig(config) }
      agentRunner?.close()
      val agent = buildAgent(config, onConfirmToolCall)
      val appContext = context.applicationContext ?: context
      val model =
        try {
          getOrCreateModel()
        } catch (e: Exception) {
          Log.w(TAG, "Deferred GenerativeModel creation until first turn", e)
          null
        }
      agentRunner =
        if (model != null) {
          AgentRunner(
            context = appContext,
            agent = agent,
            generativeModel = model,
            temperature = config.temperature,
            topK = config.topK,
            maxOutputTokens = config.maxOutputTokens,
          )
        } else {
          AgentRunner(
            context = appContext,
            agent = agent,
            temperature = config.temperature,
            topK = config.topK,
            maxOutputTokens = config.maxOutputTokens,
          )
        }
      agent
    }
  }

  /**
   * Executes a stateful multi-turn conversation step inside the session identified by [sessionId]
   * via `agentRunner.getOrCreateSession(sessionId).runAsync(content)`.
   */
  open fun runSessionTurn(
    sessionId: String,
    content: Content,
    onConfirmToolCall: suspend (toolName: String, args: Map<String, Any>) -> Boolean = { _, _ ->
      true
    },
  ): Flow<AgentEvent> = flow {
    val runner = ensureRunnerInitialized(onConfirmToolCall)
    val session = runner.getOrCreateSession(sessionId)
    emitAll(session.runAsync(content))
  }

  /**
   * Executes an ephemeral single-turn agent request via `agentRunner.runSingleTurnAsync(content)`.
   */
  open fun runSingleTurn(
    content: Content,
    onConfirmToolCall: suspend (toolName: String, args: Map<String, Any>) -> Boolean = { _, _ ->
      true
    },
  ): Flow<AgentEvent> = flow {
    val runner = ensureRunnerInitialized(onConfirmToolCall)
    emitAll(runner.runSingleTurnAsync(content))
  }

  /**
   * Returns the chronological conversation history for [sessionId] via
   * `agentRunner.getOrCreateSession(sessionId).getHistory()`.
   */
  open suspend fun getSessionHistory(
    sessionId: String,
    onConfirmToolCall: suspend (toolName: String, args: Map<String, Any>) -> Boolean = { _, _ ->
      true
    },
  ): List<Content> {
    val runner = ensureRunnerInitialized(onConfirmToolCall)
    return runner.getOrCreateSession(sessionId).getHistory()
  }

  /**
   * Closes the session handle for [sessionId] via `AgentSession.close()`, evicting its in-memory
   * history while preserving any persisted entry in [AgentSessionStore].
   */
  open suspend fun closeSession(sessionId: String) {
    runnerMutex.withLock { agentRunner }?.getOrCreateSession(sessionId)?.close()
  }

  /**
   * Deletes the conversation history for [sessionId] from both memory and [AgentSessionStore] (when
   * session persistence is enabled) via [AgentRunner.deleteSession].
   */
  open suspend fun deleteSession(
    sessionId: String,
    onConfirmToolCall: suspend (toolName: String, args: Map<String, Any>) -> Boolean = { _, _ ->
      true
    },
  ) {
    val runner = ensureRunnerInitialized(onConfirmToolCall)
    runner.deleteSession(sessionId)
  }

  /**
   * Clears all conversation histories across all sessions from both memory and [AgentSessionStore]
   * (when session persistence is enabled) via [AgentRunner.clearAllSessions].
   */
  open suspend fun clearAllSessions(
    onConfirmToolCall: suspend (toolName: String, args: Map<String, Any>) -> Boolean = { _, _ ->
      true
    }
  ) {
    val runner = ensureRunnerInitialized(onConfirmToolCall)
    runner.clearAllSessions()
  }

  /**
   * Clears all implicit static prefix caches (`.mlkit_prefix_cache`) created by
   * `StaticPrefixCachingGenerativeModel` via [GenerativeModel.clearImplicitCaches].
   */
  @OptIn(ExperimentalGenAiApi::class)
  open suspend fun clearImplicitCaches() {
    try {
      getOrCreateModel().clearImplicitCaches()
    } catch (e: Exception) {
      Log.w(TAG, "Falling back to direct prefix cache directory cleanup", e)
      val appContext = context.applicationContext ?: context
      withContext(Dispatchers.IO) {
        File(appContext.filesDir, PREFIX_CACHE_DIR_NAME).deleteRecursively()
      }
    }
  }

  /**
   * Returns a [JSONObject] summarizing the on-disk static prefix cache directory
   * (`filesDir/.mlkit_prefix_cache`) maintained by the ML Kit GenAI SDK.
   */
  open fun getPrefixCacheSnapshot(): JSONObject {
    val appContext = context.applicationContext ?: context
    val cacheDir = File(appContext.filesDir, PREFIX_CACHE_DIR_NAME)
    val indexFile = File(cacheDir, PREFIX_CACHE_INDEX_FILE_NAME)
    val entriesArray = JSONArray()
    if (indexFile.exists()) {
      try {
        val rawIndex = JSONArray(indexFile.readText())
        for (i in 0 until rawIndex.length()) {
          val item = rawIndex.optJSONObject(i) ?: continue
          val id = item.optString("id", "")
          val path = item.optString("path", "")
          val lastAccessTimeMs = item.optLong("last_access_time", 0L)
          val modelName = item.optString("model_name", "")
          val kvFile = if (path.isNotEmpty()) File(cacheDir, path) else null
          val kvFileExists = kvFile != null && kvFile.exists()
          val kvFileSizeBytes = if (kvFile != null && kvFileExists) kvFile.length() else 0L
          entriesArray.put(
            JSONObject()
              .put("id", id)
              .put("path", path)
              .put("kvFileExists", kvFileExists)
              .put("kvFileSizeBytes", kvFileSizeBytes)
              .put("kvFileSizeFormatted", formatByteSize(kvFileSizeBytes))
              .put("lastAccessTimeEpochMs", lastAccessTimeMs)
              .put("modelName", modelName)
          )
        }
      } catch (e: Exception) {
        Log.w(TAG, "Failed to parse static prefix cache index: ${indexFile.absolutePath}", e)
      }
    }
    return JSONObject()
      .put("cacheDirectory", PREFIX_CACHE_DIR_NAME)
      .put("cachedEntryCount", entriesArray.length())
      .put("entries", entriesArray)
  }

  /**
   * Builds a multimodal [Content] object combining [promptText] and an optional [imageUri].
   *
   * Demonstrates constructing `Content.builder().image(bitmap).text(promptText).build()` for the
   * Agent API.
   */
  @SuppressLint("ContentResolverUri")
  open fun buildContent(promptText: String, imageUri: Uri? = null): Content {
    val builder = Content.builder()
    if (imageUri != null) {
      try {
        context.contentResolver.openInputStream(imageUri)?.use { inputStream ->
          BitmapFactory.decodeStream(inputStream)?.let { bitmap ->
            if (!bitmap.hasAlpha()) {
              bitmap.setHasAlpha(false)
            }
            builder.image(bitmap)
          }
        }
      } catch (e: Exception) {
        Log.w(TAG, "Failed to decode attached image URI: $imageUri", e)
      }
    }
    if (promptText.isNotBlank()) {
      builder.text(promptText)
    }
    return builder.build()
  }

  /**
   * Returns a JSON representation of the live static prefix cache status (`.mlkit_prefix_cache`)
   * and discovered `@AppFunction` tool declarations for the schema viewer dialog. If platform
   * AppSearch indexing has not completed yet, returns the built-in declaration descriptors
   * alongside discovery status.
   */
  open suspend fun getAvailableToolSchemaJson(config: AgentConfig): String {
    val prefixCacheSnapshot = withContext(Dispatchers.IO) { getPrefixCacheSnapshot() }
    val discovered =
      when (config.toolMode) {
        AgentToolMode.FAST_PATH_SCOPED -> discoverTools(config.scopedFunctionIds)
        AgentToolMode.DISABLED -> emptyList()
        else -> discoverTools()
      }
    if (discovered.isNotEmpty()) {
      val discoveredArray = JSONArray()
      for (tool in discovered) {
        val obj = JSONObject().put("name", tool.name).put("description", tool.description)
        discoveredArray.put(obj)
      }
      return JSONObject()
        .put("staticPrefixCache", prefixCacheSnapshot)
        .put("toolMode", config.toolMode.displayName)
        .put("systemInstructionsLength", config.effectiveInstructions().length)
        .put("discoveredAppFunctionsCount", discovered.size)
        .put("discoveredAppFunctions", discoveredArray)
        .toString(2)
    }
    val fallbackArray = JSONArray()
    for (id in AgentDemoDataStore.BUILT_IN_FUNCTION_IDS) {
      val obj =
        JSONObject()
          .put("functionId", "com.google.mlkit.genai.demo.kotlin.AgentDemoAppFunctionService#$id")
          .put("shortName", id)
          .put("hitlGatedInAdvancedMode", config.hitlToolNames.contains(id))
      fallbackArray.put(obj)
    }
    return JSONObject()
      .put("staticPrefixCache", prefixCacheSnapshot)
      .put("toolMode", config.toolMode.displayName)
      .put("systemInstructionsLength", config.effectiveInstructions().length)
      .put(
        "discoveryStatus",
        if (config.toolMode == AgentToolMode.DISABLED) {
          "Tools disabled in current AgentConfig"
        } else {
          "AppFunctions registered in APK (live schema populated once Android AppSearch indexes the service)"
        },
      )
      .put("declaredAppFunctions", fallbackArray)
      .toString(2)
  }

  /** Closes the active [AgentRunner] and underlying [GenerativeModel]. */
  open fun close() {
    agentRunner?.close()
    agentRunner = null
    generativeModel?.close()
    generativeModel = null
  }

  private fun getOrCreateModel(): GenerativeModel {
    return generativeModel ?: Generation.getClient().also { generativeModel = it }
  }

  private suspend fun ensureRunnerInitialized(
    onConfirmToolCall: suspend (toolName: String, args: Map<String, Any>) -> Boolean
  ): AgentRunner {
    runnerMutex.withLock {
      agentRunner?.let {
        return it
      }
    }
    val unused = rebuildRunner(currentConfig, onConfirmToolCall)
    return runnerMutex.withLock { checkNotNull(agentRunner) }
  }

  companion object {
    private const val TAG = "AgentRepository"
    internal const val PREFIX_CACHE_DIR_NAME = ".mlkit_prefix_cache"
    internal const val PREFIX_CACHE_INDEX_FILE_NAME = "index"
    private const val BYTES_PER_KB = 1024.0
    private const val BYTES_PER_MB = 1024.0 * 1024.0

    internal fun formatByteSize(bytes: Long): String =
      when {
        bytes >= BYTES_PER_MB ->
          String.format(Locale.US, "%.2f MB (%d bytes)", bytes / BYTES_PER_MB, bytes)
        bytes >= BYTES_PER_KB ->
          String.format(Locale.US, "%.2f KB (%d bytes)", bytes / BYTES_PER_KB, bytes)
        else -> "$bytes bytes"
      }
  }
}
