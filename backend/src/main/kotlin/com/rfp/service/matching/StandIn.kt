package com.rfp.service.matching

import kotlin.math.abs
import kotlin.math.round

/**
 * Properties that say the same under another name. A tender asks for 15 HP and the catalog prints 11 kW, or for 1,450 rpm
 * under load where the catalog gives the 1,500 of the field.
 */
object StandIn {
    const val FIELD_SPEED = "synchronous_speed_rpm"

    /** The property whose value answers for [name] when a product does not state [name] itself. */
    fun of(name: String): String? = when {
        otherPower(name) != null -> otherPower(name)
        isFieldSpeed(name) -> null
        name.lowercase().split('_').last() == "rpm" -> FIELD_SPEED
        else -> null
    }

    fun isPower(name: String): Boolean = otherPower(name) != null

    fun isFieldSpeed(name: String): Boolean = name.lowercase().split('_').let { it.last() == "rpm" && it.any { w -> w == "synchronous" || w == "sync" } }

    private fun otherPower(name: String): String? = when {
        name.endsWith("_kw") -> name.dropLast(2) + "hp"
        name.endsWith("_hp") -> name.dropLast(2) + "kw"
        else -> null
    }

    /**
     * What [stated] says about power in the unit it is not printed in. Motors are made in steps, and the two standards call one
     * step 11 kW and 15 HP although 11 kW is 14.75: the step is what a buyer means. Between the steps it is arithmetic.
     */
    fun powers(stated: Map<String, IndexValue>): Map<String, IndexValue> = stated.mapNotNull { (name, value) ->
        val other = otherPower(name)?.takeIf { it !in stated } ?: return@mapNotNull null
        val own = value.num?.takeIf { it > 0 && value.numHi == null } ?: return@mapNotNull null
        val (from, to) = if (name.endsWith("_kw")) "kW" to "hp" else "hp" to "kW"
        val step = STEPS.firstOrNull { (kw, hp) -> abs((if (from == "kW") kw else hp) - own) <= STEP * own }
        val number = when {
            step != null -> if (from == "kW") step.second else step.first
            else -> if (from == "kW") own / KW_PER_HP else own * KW_PER_HP
        }
        // Says where it comes from, wherever it is shown.
        other to IndexValue(number, null, "${plain(number)} $to (${plain(own)} $from)".lowercase())
    }.toMap()

    private fun plain(n: Double): String = (round(n * 100) / 100).let { if (it % 1.0 == 0.0) it.toLong().toString() else it.toString() }

    private const val KW_PER_HP = 0.7456999
    private const val STEP = 0.005
    private val STEPS = listOf(0.12 to 1.0 / 6, 0.18 to 0.25, 0.25 to 1.0 / 3, 0.37 to 0.5, 0.55 to 0.75, 0.75 to 1.0, 1.1 to 1.5, 1.5 to 2.0, 2.2 to 3.0, 3.7 to 5.0, 5.5 to 7.5, 7.5 to 10.0,
        11.0 to 15.0, 15.0 to 20.0, 18.5 to 25.0, 22.0 to 30.0, 30.0 to 40.0, 37.0 to 50.0, 45.0 to 60.0, 55.0 to 75.0, 75.0 to 100.0, 90.0 to 125.0, 110.0 to 150.0, 150.0 to 200.0, 185.0 to 250.0)
}
