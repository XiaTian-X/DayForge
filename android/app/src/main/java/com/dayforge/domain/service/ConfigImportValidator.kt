package com.dayforge.domain.service

import com.dayforge.domain.model.MetricWriteRules
import com.dayforge.data.export.ConfigMapper
import com.dayforge.data.export.dto.ConfigExportDto
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.domain.model.isContractName
import java.util.UUID

/** Reject malformed configuration before replacement can delete existing data. */
internal object ConfigImportValidator {
    fun validate(config: ConfigExportDto) {
        validateIds(config.habits.map { it.uuid })
        validateIds(config.metrics.map { it.uuid })
        validateIds(config.links.map { it.uuid })
        require(config.habits.map { it.name }.distinct().size == config.habits.size) { "Duplicate habit names" }
        require(config.metrics.map { it.name }.distinct().size == config.metrics.size) { "Duplicate metric names" }
        val habits = config.habits.associateBy { it.uuid }
        val metrics = config.metrics.associateBy { it.uuid }
        config.habits.forEach { dto ->
            val habit = ConfigMapper.dtoToHabitEntity(dto)
            require(isContractName(habit.name, 100)) { "Invalid habit name" }
            validateLength(habit.description, 1000)
            validateColor(habit.colorHex)
            require(habit.targetCycles == null || habit.targetCycles > 0) { "Target cycles must be positive" }
            require(habit.targetValue >= 0) { "Target value must not be negative" }
            if (habit.habitType == HabitType.COUNTING || habit.habitType == HabitType.TIMER) {
                require(habit.targetValue > 0) { "Count and timer targets must be positive" }
            }
            if (habit.habitType == HabitType.TIMER) {
                require(habit.targetValue <= 35_791_394) { "Timer target exceeds supported seconds range" }
            }
            require(!habit.isCountdown || habit.habitType in setOf(HabitType.COUNTING, HabitType.TIMER)) { "Countdown requires count or timer habit" }
            require(habit.bestTime == null || habit.bestTime in 0..1439) { "Invalid preferred time" }
            if (habit.habitType == HabitType.GOAL) {
                require(dto.parentHabitUuid == null) { "Goals must be top-level" }
            }
            dto.parentHabitUuid?.let { parentId ->
                val parent = requireNotNull(habits[parentId]) { "Missing parent goal" }
                require(parent.type == HabitType.GOAL.name && parent.parentHabitUuid == null) { "Parent must be a top-level goal" }
            }
            when (val schedule = habit.schedule) {
                is HabitSchedule.Once -> error("Once plans require the new configuration format")
                HabitSchedule.Daily -> Unit
                is HabitSchedule.Weekly -> require(schedule.daysOfWeek.all { it in 1..7 }) { "Invalid weekday" }
                is HabitSchedule.Monthly -> require(schedule.dayOfMonth in 1..31) { "Invalid monthly day" }
                is HabitSchedule.Custom -> require(schedule.frequencyDays in 1..3650) { "Frequency must be within 1..3650 days" }
            }
            val visited = mutableSetOf(dto.uuid)
            var parentId = dto.parentHabitUuid
            while (parentId != null) {
                require(visited.add(parentId)) { "Cyclic habit hierarchy" }
                val parent = requireNotNull(habits[parentId]) { "Missing parent habit" }
                parentId = parent.parentHabitUuid
            }
        }
        config.metrics.forEach { metric ->
            require(isContractName(metric.name, 100) && isContractName(metric.unit, 50)) { "Invalid metric name or unit" }
            validateLength(metric.description, 1000)
            validateColor(metric.color)
            require(metric.decimalPlaces in 0..6) { "Invalid decimal places" }
            require(metric.aggregationType in setOf("average", "sum", "by_time")) { "Invalid aggregation type" }
            require(metric.targetDirection == null || metric.targetDirection in setOf("increase", "decrease", "range")) { "Invalid target direction" }
            require(metric.targetValue == null || MetricWriteRules.accepts(metric.targetValue)) { "Invalid target value" }
            require(metric.targetValueUpper == null || MetricWriteRules.accepts(metric.targetValueUpper)) { "Invalid upper target" }
            if (metric.targetDirection == "range") {
                require(metric.targetValue != null && metric.targetValueUpper != null && metric.targetValueUpper >= metric.targetValue) { "Invalid target range" }
            }
        }
        require(config.links.map { it.habitUuid to it.metricUuid }.distinct().size == config.links.size) { "Duplicate metric links" }
        config.links.forEach { link ->
            require(link.habitUuid in habits && link.metricUuid in metrics) { "Missing linked entity" }
            require(habits.getValue(link.habitUuid).type != HabitType.GOAL.name) { "Metric links require a basic habit" }
            require(MetricWriteRules.accepts(link.coefficient)) { "Invalid link coefficient" }
        }
    }

    private fun validateIds(ids: List<String>) {
        val canonical = ids.map {
            val value = UUID.fromString(it).toString()
            require(value.equals(it, ignoreCase = true)) { "Invalid configuration UUID" }
            value
        }
        require(canonical.distinct().size == ids.size) { "Duplicate configuration UUIDs" }
    }

    private fun validateLength(value: String, maximum: Int) {
        // Match the backend's Unicode code-point length, not UTF-16 code units.
        require(value.codePointCount(0, value.length) <= maximum) { "Text exceeds $maximum characters" }
    }

    private fun validateColor(value: String) {
        require(value.matches(Regex("#[0-9A-Fa-f]{6,8}"))) { "Invalid color" }
    }
}
