package com.dayforge.data.companion

/** Persisted IDs are independent of translations, enum names and the installed pack namespace. */
internal enum class CompanionActor(val code: String) {
    PANDA("panda"), CAT("cat")
}

internal enum class CompanionTemperament(val code: String) {
    QUIET("quiet"), CALM("calm"), HURRIED("hurried"), PLAYFUL("playful"),
    GENTLE("gentle"), TACITURN("taciturn"), SHY("shy")
}

private val builtinId = Regex("[a-z][a-z0-9_-]{0,47}")

internal data class CompanionCast(
    val actorId: String = CompanionActor.PANDA.code,
    val temperamentId: String = CompanionTemperament.QUIET.code
) {
    init { require(valid(actorId, temperamentId)) }

    val actor get() = CompanionActor.entries.firstOrNull { it.code == actorId }
    val temperament get() = CompanionTemperament.entries.firstOrNull { it.code == temperamentId }

    fun withActor(value: CompanionActor) = copy(actorId = value.code)
    fun withTemperament(value: CompanionTemperament) = copy(temperamentId = value.code)

    // A selected pack owns its slot. Never silently choose a similarly named built-in.
    fun forSlots(appearance: CompanionEntry?, personality: CompanionEntry?) = CompanionCast(
        if (appearance == null) actorId else CompanionActor.PANDA.code,
        if (personality == null) temperamentId else CompanionTemperament.QUIET.code
    )

    companion object {
        fun valid(actor: String, temperament: String) = builtinId.matches(actor) && builtinId.matches(temperament)
    }
}
