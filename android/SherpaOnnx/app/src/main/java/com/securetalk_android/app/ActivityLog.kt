package com.securetalk_android.app

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File
import java.util.Date
import java.util.UUID

enum class ActivityType {
    OFFLINE_TRANSCRIPTION,
    REALTIME_TRANSCRIPTION_AND_TRANSLATION,
    CONVERSATION_TRANSLATION,
    DICTATION_INPUT
}

enum class ActivityGeneratedFileKind {
    TRANSCRIPT,
    TRANSLATION,
    SUMMARY,
    OTHER
}

data class ActivityGeneratedFile(
    val id: String = UUID.randomUUID().toString(),
    val kind: ActivityGeneratedFileKind,
    val fileName: String,
    val filePath: String,
    val createdAt: Long = System.currentTimeMillis()
)

data class ActivityItem(
    val id: String = UUID.randomUUID().toString(),
    val type: ActivityType,
    val title: String,
    val subtitle: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val durationSeconds: Double? = null,
    val transcriptPreview: String? = null,
    val generatedFiles: MutableList<ActivityGeneratedFile> = mutableListOf()
)

class ActivityManager(private val context: Context) {
    private val sharedPreferences = context.getSharedPreferences("securetalk_activities", Context.MODE_PRIVATE)
    private val gson = Gson()
    private val storageKey = "activities_list"

    fun getActivities(): List<ActivityItem> {
        val json = sharedPreferences.getString(storageKey, null) ?: return emptyList()
        // Use TypeToken.getParameterized(...) instead of an anonymous
        // `object : TypeToken<List<ActivityItem>>() {}`. The anonymous form
        // relies on the `Signature` attribute surviving R8/ProGuard; the
        // factory form encodes the element type explicitly and is immune
        // to shrinker configuration mistakes.
        val type = TypeToken.getParameterized(List::class.java, ActivityItem::class.java).type
        return gson.fromJson(json, type) ?: emptyList()
    }

    fun addActivity(item: ActivityItem) {
        val activities = getActivities().toMutableList()
        activities.add(0, item)
        saveActivities(activities)
    }

    fun addGeneratedFile(activityId: String, file: ActivityGeneratedFile) {
        val activities = getActivities().toMutableList()
        val index = activities.indexOfFirst { it.id == activityId }
        if (index != -1) {
            activities[index].generatedFiles.removeAll { it.kind == file.kind }
            activities[index].generatedFiles.add(file)
            saveActivities(activities)
        }
    }

    private fun saveActivities(activities: List<ActivityItem>) {
        val json = gson.toJson(activities)
        sharedPreferences.edit().putString(storageKey, json).apply()
    }

    fun deleteActivity(activityId: String) {
        val activities = getActivities().toMutableList()
        val item = activities.find { it.id == activityId }
        item?.generatedFiles?.forEach {
            val file = File(it.filePath)
            if (file.exists()) {
                file.delete()
            }
        }
        activities.removeAll { it.id == activityId }
        saveActivities(activities)
    }

    fun clearAll() {
        getActivities().forEach { deleteActivity(it.id) }
        sharedPreferences.edit().remove(storageKey).apply()
    }
}
