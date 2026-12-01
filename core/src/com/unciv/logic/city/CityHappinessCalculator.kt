package com.unciv.logic.city

import com.unciv.models.ruleset.tile.ResourceType
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.stats.Stats
import com.unciv.ui.components.extensions.toPercent
import kotlin.math.floor

internal object CityHappinessCalculator {

    fun calculateCityHappiness(
        city: City,
        statsFromBuildings: StatTreeNode,
        statsFromSpecialists: Stats,
        statsFromUniquesBySource: StatTreeNode,
        statsFromTiles: Stats,
        happinessPercentBonus: Float
    ): LinkedHashMap<String, Float> {
        val civInfo = city.civ
        val newHappinessList = LinkedHashMap<String, Float>()

        if (civInfo.gameInfo.ruleset.modOptions.useCiv4LocalHappiness) {
            addCiv4LocalHappiness(city, newHappinessList)
        } else {
            addClassicCityHappiness(city, newHappinessList)
        }

        val happinessFromSpecialists = statsFromSpecialists.happiness.toInt().toFloat()
        if (happinessFromSpecialists > 0) newHappinessList["Specialists"] = happinessFromSpecialists

        newHappinessList["Buildings"] = statsFromBuildings.totalStats.happiness.toInt().toFloat()
        newHappinessList["Tile yields"] = statsFromTiles.happiness

        for ((source, stats) in statsFromUniquesBySource.children) {
            if (stats.totalStats.happiness != 0f) {
                newHappinessList[source] = (newHappinessList[source] ?: 0f) + stats.totalStats.happiness
            }
        }

        if (civInfo.isCiv4ReligionEnabled()) {
            addCiv4ReligionHappiness(city, newHappinessList)
        }

        // "[relativeAmount]% [Happiness]" scales the happiness this city produces, not its unhappiness (#16025)
        if (happinessPercentBonus != 0f) {
            for ((source, amount) in newHappinessList) {
                if (amount > 0f) newHappinessList[source] = amount * happinessPercentBonus.toPercent()
            }
        }

        return newHappinessList
    }

    private fun addCiv4LocalHappiness(city: City, happinessList: LinkedHashMap<String, Float>) {
        // Civ IV local happiness: 1 unhappy per citizen, base happy cap from difficulty,
        // +1 per connected luxury resource, plus buildings/religions/uniques.
        happinessList["Base"] = 4f
        happinessList["Population"] = -city.population.population.toFloat()
        if (city.whipAngerTurns > 0) happinessList["Whip anger"] = -1f
        if (city.draftAngerTurns > 0) happinessList["Draft anger"] = -3f

        addMilitaryPoliceHappiness(city, happinessList)
        addWarWearinessUnhappiness(city, happinessList)
        addMotherlandUnhappiness(city, happinessList)
        addEmancipationUnhappiness(city, happinessList)
        addLuxuryHappiness(city, happinessList)
    }

    private fun addMilitaryPoliceHappiness(city: City, happinessList: LinkedHashMap<String, Float>) {
        val garrisonCount = city.getCenterTile().militaryUnits.size
        if (garrisonCount <= 0) return
        var perGarrison = 0f
        city.forEachMatchingUnique(UniqueType.HappinessPerGarrisonedUnit) { unique ->
            perGarrison += unique.params[0].toFloat()
        }
        if (perGarrison > 0f) {
            happinessList["Military Police"] = garrisonCount * perGarrison
        }
    }

    private fun addWarWearinessUnhappiness(city: City, happinessList: LinkedHashMap<String, Float>) {
        val civInfo = city.civ
        if (civInfo.warWeariness.isEmpty()) return
        var activeWarWeariness = 0f
        for ((enemyName, wwPoints) in civInfo.warWeariness) {
            val enemy = civInfo.gameInfo.getCivilizationOrNull(enemyName)
            if (enemy != null && civInfo.isAtWarWith(enemy)) {
                activeWarWeariness += wwPoints
            }
        }
        if (activeWarWeariness <= 0f) return
        var wwModifier = 1f
        city.forEachMatchingUnique(UniqueType.WarWearinessModifier) { unique ->
            wwModifier += unique.params[0].toFloat() / 100f
        }
        val clampedModifier = wwModifier.coerceAtLeast(0f)
        val wwUnhappiness = floor(activeWarWeariness * city.population.population / 10f * clampedModifier)
        if (wwUnhappiness > 0f) {
            happinessList["War Weariness"] = -wwUnhappiness
        }
    }

    private fun addMotherlandUnhappiness(city: City, happinessList: LinkedHashMap<String, Float>) {
        if (city.civ == city.foundingCivObject) return
        val tileCulture = city.getCenterTile().tileCulture
        val totalCulture = tileCulture.values.sum()
        if (totalCulture <= 0f) return
        val ownCulture = tileCulture[city.civ.civName] ?: 0f
        val foreignRatio = (totalCulture - ownCulture) / totalCulture
        val motherlandUnhappiness = floor(foreignRatio * city.population.population * 0.5f)
        if (motherlandUnhappiness > 0f) {
            happinessList["Yearn for Motherland"] = -motherlandUnhappiness
        }
    }

    private fun addEmancipationUnhappiness(city: City, happinessList: LinkedHashMap<String, Float>) {
        val civInfo = city.civ
        if (civInfo.hasUnique(UniqueType.EmancipationUnhappinessPressure)) return
        val otherMajorCivs = civInfo.gameInfo.civilizations.filter {
            it != civInfo && it.isMajorCiv && it.isAlive() && civInfo.knows(it)
        }
        if (otherMajorCivs.isEmpty()) return
        val emancipationCivs = otherMajorCivs.count { it.hasUnique(UniqueType.EmancipationUnhappinessPressure) }
        if (emancipationCivs > 0) {
            val ratio = emancipationCivs.toFloat() / otherMajorCivs.size
            val emancipationUnhappiness = floor(ratio * city.population.population * 0.5f).coerceAtLeast(1f)
            happinessList["We demand Emancipation!"] = -emancipationUnhappiness
        }
    }

    private fun addLuxuryHappiness(city: City, happinessList: LinkedHashMap<String, Float>) {
        val luxuryCount = city.civ.getCivResourceSupply()
            .count { it.resource.resourceType == ResourceType.Luxury && it.amount > 0 }
        if (luxuryCount > 0) {
            happinessList["Luxury resources"] = luxuryCount.toFloat()
        }
    }

    private fun addClassicCityHappiness(city: City, happinessList: LinkedHashMap<String, Float>) {
        val cityUnhappinessPercent = city.getMatchingUniques(UniqueType.UnhappinessFromCitiesPercentage)
            .sumOf { it.params[0].toInt() } / 100f
        happinessList["Cities"] = -3f * 0.25f * (1f + cityUnhappinessPercent)

        val specialists = city.population.getNewSpecialists().values.sum()
        val normalPop = (city.population.population - specialists).coerceAtLeast(0)
        val popUnhappinessPercent = city.getMatchingUniques(UniqueType.UnhappinessFromPopulationTypePercentageChange)
            .filter { it.params[1] == "Population" || it.params[1] == "All" }
            .sumOf { it.params[0].toInt() } / 100f
        val specialistUnhappinessPercent = city.getMatchingUniques(UniqueType.UnhappinessFromPopulationTypePercentageChange)
            .filter { it.params[1] == "Specialists" || it.params[1] == "Population" || it.params[1] == "All" }
            .sumOf { it.params[0].toInt() } / 100f
        happinessList["Population"] = -(normalPop * (1f + popUnhappinessPercent) + specialists * (1f + specialistUnhappinessPercent)) * 0.25f
    }

    private fun addCiv4ReligionHappiness(city: City, happinessList: LinkedHashMap<String, Float>) {
        val stateReligion = city.civ.civ4Religion.stateReligion
        if (stateReligion != null && stateReligion in city.presentReligions) {
            var stateRelHappiness = 1f
            city.forEachMatchingUnique(UniqueType.StateReligionHappiness) { unique ->
                stateRelHappiness += unique.params[0].toFloat()
            }
            happinessList["State Religion"] = stateRelHappiness
        }
        if (city.presentReligions.isNotEmpty()) {
            var perRelHappiness = 0f
            city.forEachMatchingUnique(UniqueType.HappinessPerPresentReligion) { unique ->
                perRelHappiness += unique.params[0].toFloat()
            }
            if (perRelHappiness != 0f) {
                happinessList["Religions"] = perRelHappiness * city.presentReligions.size
            }
        }
    }
}
