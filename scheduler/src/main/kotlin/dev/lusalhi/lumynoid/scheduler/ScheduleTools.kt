package dev.lusalhi.lumynoid.scheduler

import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.ScheduleCreateResult
import dev.lusalhi.lumynoid.core.ScheduleDayOfWeek
import dev.lusalhi.lumynoid.core.ScheduleUpdateResult
import dev.lusalhi.lumynoid.core.ScheduledTask
import dev.lusalhi.lumynoid.core.SchedulerPort
import dev.lusalhi.lumynoid.core.TaskSchedule
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.ToolProvider
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.isPaused
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.ZoneId

/**
 * Registers workspace-free `schedule_*` tools backed by [SchedulerPort] (AD-6, AD-7, AD-16).
 *
 * All [Tool.assess] and [Tool.describe] implementations are pure and deterministic from `args`
 * alone so resumed approvals never drift into `APPROVAL_CHANGED` (AD-7). Scope is derived solely
 * from the verified [ToolContext.projectId]; tool arguments can never specify or alter project scope.
 */
class ScheduleToolProvider(
    private val scheduler: SchedulerPort,
    private val systemZone: () -> ZoneId = ZoneId::systemDefault,
) : ToolProvider {

    private val registered: List<Tool> = listOf(
        ScheduleCreateTool(),
        ScheduleListTool(),
        ScheduleUpdateTool(),
        ScheduleDeleteTool(),
    )

    override fun tools(): List<Tool> = registered

    private inner class ScheduleCreateTool : Tool {
        override val name: String = TOOL_CREATE
        override val requiresWorkspace: Boolean = false
        override val description: String =
            "Create a scheduled task (once, daily, or weekly) in the current chat's scope. " +
                "Requires user approval showing the full task prompt and schedule time."
        override val inputSchema: JsonObject = buildScheduleSchema(includeScheduleId = false, includeEnabled = false)

        override fun assess(args: JsonObject): RiskAssessment =
            if (parseScheduleSpec(args, requireScheduleId = false, allowEnabled = false) != null) {
                RiskAssessment.PERSISTENT
            } else {
                RiskAssessment.DENIED
            }

        override fun describe(args: JsonObject): UiText =
            UiText(CARD_CREATE, describeScheduleArgs(args, includeScheduleId = false, includeEnabled = false))

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
            val spec = parseScheduleSpec(args, requireScheduleId = false, allowEnabled = false)
                ?: return ToolOutcome("Invalid schedule_create arguments.", succeeded = false)
            if (!hasConsistentScope(context)) {
                return ToolOutcome("Project scope is unavailable.", succeeded = false)
            }
            val schedule = spec.toTaskSchedule(spec.zoneId ?: systemZone().id)
            return when (val result = scheduler.create(spec.prompt, schedule, projectId = context.projectId)) {
                is ScheduleCreateResult.Created ->
                    ToolOutcome(
                        scheduleJson(result.task, pausedForPermission = result.pausedForPermission).toString(),
                        target = result.task.id,
                        succeeded = true,
                    )
                ScheduleCreateResult.InvalidInput ->
                    ToolOutcome(
                        "Schedule could not be created: invalid schedule or time is not in the future.",
                        succeeded = false,
                    )
                ScheduleCreateResult.ExactAlarmPermissionRequired ->
                    ToolOutcome(
                        "Schedule could not be created: exact alarm permission is required.",
                        succeeded = false,
                    )
                ScheduleCreateResult.ProjectUnavailable ->
                    ToolOutcome(
                        "Schedule could not be created: project is unavailable.",
                        succeeded = false,
                    )
            }
        }
    }

    private inner class ScheduleListTool : Tool {
        override val name: String = TOOL_LIST
        override val requiresWorkspace: Boolean = false
        override val description: String =
            "List scheduled tasks belonging to the current chat's scope."
        override val inputSchema: JsonObject = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {})
            put("additionalProperties", false)
            put("required", JsonArray(emptyList()))
        }

        override fun assess(args: JsonObject): RiskAssessment =
            if (args.isEmpty()) RiskAssessment.READ_ONLY else RiskAssessment.DENIED

        override fun describe(args: JsonObject): UiText = UiText(CARD_LIST)

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
            if (args.isNotEmpty()) {
                return ToolOutcome("Invalid schedule_list arguments.", succeeded = false)
            }
            if (!hasConsistentScope(context)) {
                return ToolOutcome("Project scope is unavailable.", succeeded = false)
            }
            val exactAllowed = scheduler.canScheduleExactAlarms()
            val scoped = scheduler.observeAll().first().filter { it.projectId == context.projectId }
            val output = buildJsonObject {
                put(
                    "schedules",
                    JsonArray(
                        scoped.map { task ->
                            scheduleJson(
                                task,
                                pausedForPermission = task.isPaused(exactAllowed),
                            )
                        },
                    ),
                )
            }
            return ToolOutcome(output.toString(), succeeded = true)
        }
    }

    private inner class ScheduleUpdateTool : Tool {
        override val name: String = TOOL_UPDATE
        override val requiresWorkspace: Boolean = false
        override val description: String =
            "Update an existing scheduled task's prompt, timing, or enabled state in the current chat's scope. " +
                "Preserves its project scope and requires user approval."
        override val inputSchema: JsonObject = buildScheduleSchema(includeScheduleId = true, includeEnabled = true)

        override fun assess(args: JsonObject): RiskAssessment =
            if (parseScheduleSpec(args, requireScheduleId = true, allowEnabled = true) != null) {
                RiskAssessment.PERSISTENT
            } else {
                RiskAssessment.DENIED
            }

        override fun describe(args: JsonObject): UiText =
            UiText(CARD_UPDATE, describeScheduleArgs(args, includeScheduleId = true, includeEnabled = true))

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
            val spec = parseScheduleSpec(args, requireScheduleId = true, allowEnabled = true)
                ?: return ToolOutcome("Invalid schedule_update arguments.", succeeded = false)
            val scheduleId = checkNotNull(spec.scheduleId)
            if (!hasConsistentScope(context)) {
                return ToolOutcome("Project scope is unavailable.", target = scheduleId, succeeded = false)
            }
            val existing = scheduler.observeAll().first().firstOrNull { it.id == scheduleId }
            if (existing == null || existing.projectId != context.projectId) {
                return ToolOutcome(NOT_FOUND_MESSAGE, target = scheduleId, succeeded = false)
            }
            val newSchedule = spec.toTaskSchedule(spec.zoneId ?: systemZone().id)
            if (spec.enabled == false && existing.enabled) {
                when (scheduler.setEnabled(scheduleId, false)) {
                    is ScheduleUpdateResult.Updated -> Unit
                    ScheduleUpdateResult.NotFound ->
                        return ToolOutcome(NOT_FOUND_MESSAGE, target = scheduleId, succeeded = false)
                    ScheduleUpdateResult.InvalidInput ->
                        return ToolOutcome(
                            "Schedule could not be updated: invalid schedule or time is not in the future.",
                            target = scheduleId,
                            succeeded = false,
                        )
                    ScheduleUpdateResult.ExactAlarmPermissionRequired ->
                        return ToolOutcome(
                            "Schedule could not be updated: exact alarm permission is required.",
                            target = scheduleId,
                            succeeded = false,
                        )
                }
                return when (val result = scheduler.update(scheduleId, spec.prompt, newSchedule)) {
                    is ScheduleUpdateResult.Updated ->
                        ToolOutcome(
                            scheduleJson(result.task, pausedForPermission = result.pausedForPermission).toString(),
                            target = result.task.id,
                            succeeded = true,
                        )
                    ScheduleUpdateResult.NotFound ->
                        ToolOutcome(NOT_FOUND_MESSAGE, target = scheduleId, succeeded = false)
                    ScheduleUpdateResult.InvalidInput -> {
                        withContext(NonCancellable) { runCatching { scheduler.setEnabled(scheduleId, true) } }
                        ToolOutcome(
                            "Schedule could not be updated: invalid schedule or time is not in the future.",
                            target = scheduleId,
                            succeeded = false,
                        )
                    }
                    ScheduleUpdateResult.ExactAlarmPermissionRequired -> {
                        withContext(NonCancellable) { runCatching { scheduler.setEnabled(scheduleId, true) } }
                        ToolOutcome(
                            "Schedule could not be updated: exact alarm permission is required.",
                            target = scheduleId,
                            succeeded = false,
                        )
                    }
                }
            }
            val updateResult = when (val result = scheduler.update(scheduleId, spec.prompt, newSchedule)) {
                is ScheduleUpdateResult.Updated -> result
                ScheduleUpdateResult.NotFound ->
                    return ToolOutcome(NOT_FOUND_MESSAGE, target = scheduleId, succeeded = false)
                ScheduleUpdateResult.InvalidInput ->
                    return ToolOutcome(
                        "Schedule could not be updated: invalid schedule or time is not in the future.",
                        target = scheduleId,
                        succeeded = false,
                    )
                ScheduleUpdateResult.ExactAlarmPermissionRequired ->
                    return ToolOutcome(
                        "Schedule could not be updated: exact alarm permission is required.",
                        target = scheduleId,
                        succeeded = false,
                    )
            }
            val updated = updateResult.task
            val requestedEnabled = spec.enabled
            if (requestedEnabled != null && requestedEnabled != updated.enabled) {
                return when (val toggle = scheduler.setEnabled(scheduleId, requestedEnabled)) {
                    is ScheduleUpdateResult.Updated ->
                        ToolOutcome(
                            scheduleJson(toggle.task, pausedForPermission = toggle.pausedForPermission).toString(),
                            target = toggle.task.id,
                            succeeded = true,
                        )
                    ScheduleUpdateResult.NotFound ->
                        ToolOutcome(NOT_FOUND_MESSAGE, target = scheduleId, succeeded = false)
                    ScheduleUpdateResult.InvalidInput ->
                        ToolOutcome(
                            "Schedule updated, but could not be enabled: time is not in the future.",
                            target = scheduleId,
                            succeeded = false,
                        )
                    ScheduleUpdateResult.ExactAlarmPermissionRequired ->
                        ToolOutcome(
                            "Schedule updated, but could not be enabled: exact alarm permission is required.",
                            target = scheduleId,
                            succeeded = false,
                        )
                }
            }
            return ToolOutcome(
                scheduleJson(updated, pausedForPermission = updateResult.pausedForPermission).toString(),
                target = updated.id,
                succeeded = true,
            )
        }
    }

    private inner class ScheduleDeleteTool : Tool {
        override val name: String = TOOL_DELETE
        override val requiresWorkspace: Boolean = false
        override val description: String =
            "Delete a scheduled task in the current chat's scope and cancel its future runs. Requires user approval."
        override val inputSchema: JsonObject = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put(ARG_SCHEDULE_ID, buildJsonObject {
                    put("type", "string")
                    put("minLength", 1)
                    put("description", "ID of the scheduled task to delete.")
                })
            })
            put("additionalProperties", false)
            put("required", JsonArray(listOf(JsonPrimitive(ARG_SCHEDULE_ID))))
        }

        override fun assess(args: JsonObject): RiskAssessment =
            if (parseDeleteId(args) != null) RiskAssessment.DESTRUCTIVE else RiskAssessment.DENIED

        override fun describe(args: JsonObject): UiText {
            val id = strictNonBlankString(args, ARG_SCHEDULE_ID)?.trim()
            val fields = if (id != null) mapOf(UI_SCHEDULE_ID to JsonPrimitive(id)) else emptyMap()
            return UiText(CARD_DELETE, fields)
        }

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
            val scheduleId = parseDeleteId(args)
                ?: return ToolOutcome("Invalid schedule_delete arguments.", succeeded = false)
            if (!hasConsistentScope(context)) {
                return ToolOutcome("Project scope is unavailable.", target = scheduleId, succeeded = false)
            }
            val existing = scheduler.observeAll().first().firstOrNull { it.id == scheduleId }
            if (existing == null || existing.projectId != context.projectId) {
                return ToolOutcome(NOT_FOUND_MESSAGE, target = scheduleId, succeeded = false)
            }
            val deleted = scheduler.delete(scheduleId)
            if (!deleted) {
                return ToolOutcome(NOT_FOUND_MESSAGE, target = scheduleId, succeeded = false)
            }
            val output = buildJsonObject {
                put("deleted", true)
                put(ARG_SCHEDULE_ID, scheduleId)
            }
            return ToolOutcome(output.toString(), target = scheduleId, succeeded = true)
        }
    }

    private data class ParsedScheduleSpec(
        val scheduleId: String?,
        val prompt: String,
        val kind: String,
        val triggerAtMillis: Long?,
        val hour: Int?,
        val minute: Int?,
        val days: Set<ScheduleDayOfWeek>?,
        val zoneId: String?,
        val enabled: Boolean?,
    ) {
        fun toTaskSchedule(resolvedZoneId: String): TaskSchedule = when (kind) {
            KIND_ONCE -> TaskSchedule.Once(checkNotNull(triggerAtMillis), resolvedZoneId)
            KIND_DAILY -> TaskSchedule.Daily(checkNotNull(hour), checkNotNull(minute), resolvedZoneId)
            KIND_WEEKLY -> TaskSchedule.Weekly(
                days = checkNotNull(days),
                hour = checkNotNull(hour),
                minute = checkNotNull(minute),
                zoneId = resolvedZoneId,
            )
            else -> error("Unsupported schedule kind: $kind")
        }
    }

    private sealed interface OptionalField<out T> {
        data object Absent : OptionalField<Nothing>
        data object Invalid : OptionalField<Nothing>
        data class Present<T>(val value: T) : OptionalField<T>
    }

    private fun hasConsistentScope(context: ToolContext): Boolean =
        context.workspaceId == null || context.projectId != null

    private fun parseDeleteId(args: JsonObject): String? {
        if (args.size != 1 || ARG_SCHEDULE_ID !in args) return null
        return strictNonBlankString(args, ARG_SCHEDULE_ID)?.trim()
    }

    private fun parseScheduleSpec(
        args: JsonObject,
        requireScheduleId: Boolean,
        allowEnabled: Boolean,
    ): ParsedScheduleSpec? {
        val scheduleId = if (requireScheduleId) {
            strictNonBlankString(args, ARG_SCHEDULE_ID)?.trim() ?: return null
        } else {
            if (ARG_SCHEDULE_ID in args) return null
            null
        }
        val prompt = strictNonBlankString(args, ARG_PROMPT)?.trim() ?: return null
        val kind = strictNonBlankString(args, ARG_KIND) ?: return null

        val zoneField = parseOptionalZone(args)
        if (zoneField is OptionalField.Invalid) return null
        val zoneId = (zoneField as? OptionalField.Present)?.value

        val enabledField = if (allowEnabled) {
            parseOptionalBoolean(args, ARG_ENABLED)
        } else {
            if (ARG_ENABLED in args) OptionalField.Invalid else OptionalField.Absent
        }
        if (enabledField is OptionalField.Invalid) return null
        val enabled = (enabledField as? OptionalField.Present)?.value

        val allowedKeys = HashSet<String>().apply {
            if (requireScheduleId) add(ARG_SCHEDULE_ID)
            add(ARG_PROMPT)
            add(ARG_KIND)
            if (zoneId != null) add(ARG_ZONE_ID)
            if (enabled != null) add(ARG_ENABLED)
        }

        return when (kind) {
            KIND_ONCE -> {
                allowedKeys += ARG_TRIGGER_AT_MILLIS
                if (args.keys != allowedKeys) return null
                val triggerAtMillis = strictLong(args, ARG_TRIGGER_AT_MILLIS)
                    ?.takeIf { it > 0L } ?: return null
                ParsedScheduleSpec(
                    scheduleId = scheduleId,
                    prompt = prompt,
                    kind = kind,
                    triggerAtMillis = triggerAtMillis,
                    hour = null,
                    minute = null,
                    days = null,
                    zoneId = zoneId,
                    enabled = enabled,
                )
            }
            KIND_DAILY -> {
                allowedKeys += ARG_HOUR
                allowedKeys += ARG_MINUTE
                if (args.keys != allowedKeys) return null
                val hour = strictInt(args, ARG_HOUR)?.takeIf { it in 0..23 } ?: return null
                val minute = strictInt(args, ARG_MINUTE)?.takeIf { it in 0..59 } ?: return null
                ParsedScheduleSpec(
                    scheduleId = scheduleId,
                    prompt = prompt,
                    kind = kind,
                    triggerAtMillis = null,
                    hour = hour,
                    minute = minute,
                    days = null,
                    zoneId = zoneId,
                    enabled = enabled,
                )
            }
            KIND_WEEKLY -> {
                allowedKeys += ARG_HOUR
                allowedKeys += ARG_MINUTE
                allowedKeys += ARG_DAYS
                if (args.keys != allowedKeys) return null
                val hour = strictInt(args, ARG_HOUR)?.takeIf { it in 0..23 } ?: return null
                val minute = strictInt(args, ARG_MINUTE)?.takeIf { it in 0..59 } ?: return null
                val days = strictDays(args, ARG_DAYS) ?: return null
                ParsedScheduleSpec(
                    scheduleId = scheduleId,
                    prompt = prompt,
                    kind = kind,
                    triggerAtMillis = null,
                    hour = hour,
                    minute = minute,
                    days = days,
                    zoneId = zoneId,
                    enabled = enabled,
                )
            }
            else -> null
        }
    }

    private fun describeScheduleArgs(
        args: JsonObject,
        includeScheduleId: Boolean,
        includeEnabled: Boolean,
    ): Map<String, JsonPrimitive> = buildMap {
        if (includeScheduleId) {
            strictNonBlankString(args, ARG_SCHEDULE_ID)?.trim()?.let { put(UI_SCHEDULE_ID, JsonPrimitive(it)) }
        }
        strictNonBlankString(args, ARG_PROMPT)?.trim()?.let { put(UI_PROMPT, JsonPrimitive(it)) }
        val kind = strictNonBlankString(args, ARG_KIND)
        if (kind in VALID_KINDS) {
            put(UI_KIND, JsonPrimitive(kind!!))
            when (kind) {
                KIND_ONCE -> {
                    strictLong(args, ARG_TRIGGER_AT_MILLIS)?.takeIf { it > 0L }?.let {
                        put(UI_TRIGGER_AT_MILLIS, JsonPrimitive(it))
                    }
                }
                KIND_DAILY -> {
                    strictInt(args, ARG_HOUR)?.takeIf { it in 0..23 }?.let { put(UI_HOUR, JsonPrimitive(it)) }
                    strictInt(args, ARG_MINUTE)?.takeIf { it in 0..59 }?.let { put(UI_MINUTE, JsonPrimitive(it)) }
                }
                KIND_WEEKLY -> {
                    strictInt(args, ARG_HOUR)?.takeIf { it in 0..23 }?.let { put(UI_HOUR, JsonPrimitive(it)) }
                    strictInt(args, ARG_MINUTE)?.takeIf { it in 0..59 }?.let { put(UI_MINUTE, JsonPrimitive(it)) }
                    strictDays(args, ARG_DAYS)?.let { days ->
                        put(UI_DAYS, JsonPrimitive(canonicalDays(days).joinToString(",") { it.wireName() }))
                    }
                }
            }
        }
        val zone = parseOptionalZone(args)
        if (zone is OptionalField.Present) {
            put(UI_ZONE_ID, JsonPrimitive(zone.value))
        }
        if (includeEnabled) {
            val enabled = parseOptionalBoolean(args, ARG_ENABLED)
            if (enabled is OptionalField.Present) {
                put(UI_ENABLED, JsonPrimitive(enabled.value))
            }
        }
    }

    private fun parseOptionalZone(args: JsonObject): OptionalField<String> {
        if (ARG_ZONE_ID !in args) return OptionalField.Absent
        val zone = strictNonBlankString(args, ARG_ZONE_ID) ?: return OptionalField.Invalid
        return if (ScheduleCalculator.isValidZoneId(zone)) OptionalField.Present(zone) else OptionalField.Invalid
    }

    private fun parseOptionalBoolean(args: JsonObject, key: String): OptionalField<Boolean> {
        if (key !in args) return OptionalField.Absent
        val value = strictBoolean(args, key) ?: return OptionalField.Invalid
        return OptionalField.Present(value)
    }

    companion object {
        const val TOOL_CREATE = "schedule_create"
        const val TOOL_LIST = "schedule_list"
        const val TOOL_UPDATE = "schedule_update"
        const val TOOL_DELETE = "schedule_delete"

        const val CARD_CREATE = "card.schedule.create"
        const val CARD_LIST = "card.schedule.list"
        const val CARD_UPDATE = "card.schedule.update"
        const val CARD_DELETE = "card.schedule.delete"

        private const val ARG_SCHEDULE_ID = "schedule_id"
        private const val ARG_PROMPT = "prompt"
        private const val ARG_KIND = "kind"
        private const val ARG_TRIGGER_AT_MILLIS = "trigger_at_millis"
        private const val ARG_HOUR = "hour"
        private const val ARG_MINUTE = "minute"
        private const val ARG_DAYS = "days"
        private const val ARG_ZONE_ID = "zone_id"
        private const val ARG_ENABLED = "enabled"

        private const val UI_SCHEDULE_ID = "scheduleId"
        private const val UI_PROMPT = "prompt"
        private const val UI_KIND = "kind"
        private const val UI_TRIGGER_AT_MILLIS = "triggerAtMillis"
        private const val UI_HOUR = "hour"
        private const val UI_MINUTE = "minute"
        private const val UI_DAYS = "days"
        private const val UI_ZONE_ID = "zoneId"
        private const val UI_ENABLED = "enabled"

        private const val KIND_ONCE = "once"
        private const val KIND_DAILY = "daily"
        private const val KIND_WEEKLY = "weekly"
        private val VALID_KINDS = setOf(KIND_ONCE, KIND_DAILY, KIND_WEEKLY)

        private const val NOT_FOUND_MESSAGE = "Schedule not found."

        private fun strictNonBlankString(args: JsonObject, key: String): String? {
            val primitive = args[key] as? JsonPrimitive ?: return null
            if (!primitive.isString) return null
            return primitive.content.takeIf { it.isNotBlank() }
        }

        private fun strictLong(args: JsonObject, key: String): Long? {
            val primitive = args[key] as? JsonPrimitive ?: return null
            if (primitive.isString) return null
            return primitive.content.toLongOrNull()
        }

        private fun strictInt(args: JsonObject, key: String): Int? {
            val primitive = args[key] as? JsonPrimitive ?: return null
            if (primitive.isString) return null
            return primitive.content.toIntOrNull()
        }

        private fun strictBoolean(args: JsonObject, key: String): Boolean? {
            val primitive = args[key] as? JsonPrimitive ?: return null
            if (primitive.isString) return null
            return when (primitive.content) {
                "true" -> true
                "false" -> false
                else -> null
            }
        }

        private fun strictDays(args: JsonObject, key: String): Set<ScheduleDayOfWeek>? {
            val array = args[key] as? JsonArray ?: return null
            if (array.isEmpty()) return null
            val parsed = HashSet<ScheduleDayOfWeek>(array.size)
            for (element in array) {
                val primitive = element as? JsonPrimitive ?: return null
                if (!primitive.isString) return null
                val day = parseDayOfWeek(primitive.content) ?: return null
                parsed += day
            }
            return canonicalDays(parsed).toCollection(LinkedHashSet())
        }

        private fun parseDayOfWeek(wireName: String): ScheduleDayOfWeek? = when (wireName) {
            "monday" -> ScheduleDayOfWeek.MONDAY
            "tuesday" -> ScheduleDayOfWeek.TUESDAY
            "wednesday" -> ScheduleDayOfWeek.WEDNESDAY
            "thursday" -> ScheduleDayOfWeek.THURSDAY
            "friday" -> ScheduleDayOfWeek.FRIDAY
            "saturday" -> ScheduleDayOfWeek.SATURDAY
            "sunday" -> ScheduleDayOfWeek.SUNDAY
            else -> null
        }

        private fun ScheduleDayOfWeek.wireName(): String = when (this) {
            ScheduleDayOfWeek.MONDAY -> "monday"
            ScheduleDayOfWeek.TUESDAY -> "tuesday"
            ScheduleDayOfWeek.WEDNESDAY -> "wednesday"
            ScheduleDayOfWeek.THURSDAY -> "thursday"
            ScheduleDayOfWeek.FRIDAY -> "friday"
            ScheduleDayOfWeek.SATURDAY -> "saturday"
            ScheduleDayOfWeek.SUNDAY -> "sunday"
        }

        private fun canonicalDays(days: Set<ScheduleDayOfWeek>): List<ScheduleDayOfWeek> =
            ScheduleDayOfWeek.entries.filter { it in days }

        private fun scheduleJson(
            task: ScheduledTask,
            pausedForPermission: Boolean = false,
        ): JsonObject = buildJsonObject {
            put(ARG_SCHEDULE_ID, task.id)
            put(ARG_PROMPT, task.prompt)
            when (val schedule = task.schedule) {
                is TaskSchedule.Once -> {
                    put(ARG_KIND, KIND_ONCE)
                    put(ARG_TRIGGER_AT_MILLIS, schedule.triggerAtMillis)
                    put(ARG_ZONE_ID, schedule.zoneId)
                }
                is TaskSchedule.Daily -> {
                    put(ARG_KIND, KIND_DAILY)
                    put(ARG_HOUR, schedule.hour)
                    put(ARG_MINUTE, schedule.minute)
                    put(ARG_ZONE_ID, schedule.zoneId)
                }
                is TaskSchedule.Weekly -> {
                    put(ARG_KIND, KIND_WEEKLY)
                    put(ARG_HOUR, schedule.hour)
                    put(ARG_MINUTE, schedule.minute)
                    put(ARG_DAYS, JsonArray(canonicalDays(schedule.days).map { JsonPrimitive(it.wireName()) }))
                    put(ARG_ZONE_ID, schedule.zoneId)
                }
            }
            put(ARG_ENABLED, task.enabled)
            if (pausedForPermission) {
                put("paused_for_exact_alarm_permission", true)
            } else {
                task.nextFireAtMillis?.let { put("next_fire_at_millis", it) }
            }
            put("conversation_id", task.conversationId)
        }

        private fun buildScheduleSchema(includeScheduleId: Boolean, includeEnabled: Boolean): JsonObject = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                if (includeScheduleId) {
                    put(ARG_SCHEDULE_ID, buildJsonObject {
                        put("type", "string")
                        put("minLength", 1)
                        put("description", "ID of the existing schedule in this chat's scope.")
                    })
                }
                put(ARG_PROMPT, buildJsonObject {
                    put("type", "string")
                    put("minLength", 1)
                    put("description", "Full task prompt to run when the schedule fires.")
                })
                put(ARG_KIND, buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf(KIND_ONCE, KIND_DAILY, KIND_WEEKLY).map(::JsonPrimitive)))
                    put("description", "Schedule recurrence kind.")
                })
                put(ARG_TRIGGER_AT_MILLIS, buildJsonObject {
                    put("type", "integer")
                    put("description", "UTC epoch milliseconds when kind is once.")
                })
                put(ARG_HOUR, buildJsonObject {
                    put("type", "integer")
                    put("minimum", 0)
                    put("maximum", 23)
                    put("description", "Local hour (0-23) when kind is daily or weekly.")
                })
                put(ARG_MINUTE, buildJsonObject {
                    put("type", "integer")
                    put("minimum", 0)
                    put("maximum", 59)
                    put("description", "Local minute (0-59) when kind is daily or weekly.")
                })
                put(ARG_DAYS, buildJsonObject {
                    put("type", "array")
                    put("minItems", 1)
                    put("items", buildJsonObject {
                        put("type", "string")
                        put(
                            "enum",
                            JsonArray(ScheduleDayOfWeek.entries.map { JsonPrimitive(it.wireName()) }),
                        )
                    })
                    put("description", "Weekdays when kind is weekly.")
                })
                put(ARG_ZONE_ID, buildJsonObject {
                    put("type", "string")
                    put("description", "Optional IANA time zone ID; defaults to the device time zone.")
                })
                if (includeEnabled) {
                    put(ARG_ENABLED, buildJsonObject {
                        put("type", "boolean")
                        put("description", "Optional enabled state.")
                    })
                }
            })
            put("additionalProperties", false)
            put(
                "required",
                JsonArray(
                    buildList {
                        if (includeScheduleId) add(JsonPrimitive(ARG_SCHEDULE_ID))
                        add(JsonPrimitive(ARG_PROMPT))
                        add(JsonPrimitive(ARG_KIND))
                    },
                ),
            )
        }
    }
}
