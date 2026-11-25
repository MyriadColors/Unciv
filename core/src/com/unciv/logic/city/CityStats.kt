package com.unciv.logic.city

import com.unciv.logic.automation.Timers.Companion.timeThis
import com.unciv.logic.map.tile.RoadStatus
import com.unciv.models.Counter
import com.unciv.models.ruleset.Building
import com.unciv.models.ruleset.Building.BuildingType
import com.unciv.models.ruleset.IConstruction
import com.unciv.models.ruleset.INonPerpetualConstruction
import com.unciv.models.ruleset.unique.Unique
import com.unciv.models.ruleset.unique.UniqueTarget
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.models.stats.Stat
import com.unciv.models.stats.StatMap
import com.unciv.models.stats.Stats
import com.unciv.ui.components.extensions.toPercent
import com.unciv.utils.DebugUtils
import yairm210.purity.annotations.InternalState
import yairm210.purity.annotations.LocalState
import yairm210.purity.annotations.Pure
import yairm210.purity.annotations.Readonly
import kotlin.math.min

class StatTreeNode {
    val children = LinkedHashMap<String, StatTreeNode>()
    private var innerStats: Stats? = null

    fun setInnerStat(stat: Stat, value: Float) {
        if (innerStats == null) innerStats = Stats()
        innerStats!![stat] = value
    }

    private fun addInnerStats(stats: Stats) {
        if (innerStats == null) innerStats = stats.clone() // Copy the stats instead of referencing them
        else innerStats!!.add(stats) // What happens if we add 2 stats to the same leaf?
    }

    fun addStats(newStats: Stats?, vararg hierarchyList: String) {
        if (newStats == null) return
        if (newStats.isEmpty()) return
        if (hierarchyList.isEmpty()) {
            addInnerStats(newStats)
            return
        }
        val childName = hierarchyList.first()
        if (!children.containsKey(childName))
            children[childName] = StatTreeNode()
        children[childName]!!.addStats(newStats, *hierarchyList.drop(1).toTypedArray())
    }

    fun add(otherTree: StatTreeNode) {
        if (otherTree.innerStats != null) addInnerStats(otherTree.innerStats!!)
        for ((key, value) in otherTree.children) {
            if (!children.containsKey(key)) children[key] = value
            else children[key]!!.add(value)
        }
    }

    fun clone() : StatTreeNode {
        val new = StatTreeNode()
        new.innerStats = this.innerStats?.clone()
        new.children.putAll(this.children.mapValues { it.value.clone() })
        return new
    }

    val totalStats: Stats
        get() {
            val toReturn = Stats()
            if (innerStats != null) toReturn.add(innerStats!!)
            for (child in children.values) toReturn.add(child.totalStats)
            return toReturn
        }
}

/** Holds and calculates [Stats] for a city.
 *
 * No field needs to be saved, all are calculated on the fly,
 * so its field in [City] is @Transient and no such annotation is needed here.
 */
class CityStats(val city: City) {
    //region Fields, Transient

    var baseStatTree = StatTreeNode()

    var statPercentBonusTree = StatTreeNode()

    // Computed from baseStatList and statPercentBonusList - this is so the players can see a breakdown
    var finalStatList = LinkedHashMap<String, Stats>()

    var happinessList = LinkedHashMap<String, Float>()

    var statsFromTiles = Stats()

    var currentCityStats: Stats = Stats()  // This is so we won't have to calculate this multiple times - takes a lot of time, especially on phones

    //endregion
    //region Pure Functions

    @Readonly
    private fun isConnectedForTradeRoute(partner: City): Boolean {
        val ownContinent = city.getCenterTile().getContinent()
        val partnerContinent = partner.getCenterTile().getContinent()
        val sameContinent = ownContinent >= 0 && ownContinent == partnerContinent
        val bothCoastal = city.isCoastal() && partner.isCoastal()
        if (sameContinent) {
            val ownConnected = city.isCapital() || city.isConnectedToCapital()
            val partnerConnected = partner.isCapital() || partner.isConnectedToCapital()
            if (ownConnected && partnerConnected) return true
            if (bothCoastal) return true
            return false
        }
        // Overseas / intercontinental trade route requires both cities coastal and ocean-going trade capability
        if (!bothCoastal) return false
        return city.civ.tech.isResearched("Astronomy")
    }

    @Readonly
    fun getTradeRouteSlots(): Int {
        var slots = 1
        city.forEachMatchingUnique(UniqueType.AdditionalTradeRoutes) { unique ->
            if (city.matchesFilter(unique.params[1]))
                slots += unique.params[0].toInt()
        }
        return slots.coerceAtLeast(1)
    }

    private fun getStatsFromTradeRoute(): Stats {
        val stats = Stats()
        val tradeSlots = getTradeRouteSlots()
        val ownContinent = city.getCenterTile().getContinent()

        fun routeYieldFor(partner: City): Float {
            val baseYield = 1f + partner.population.population * 0.1f
            var multiplier = 1f
            if (partner.civ != city.civ) multiplier *= 2f
            val partnerContinent = partner.getCenterTile().getContinent()
            if (ownContinent >= 0 && partnerContinent >= 0 && ownContinent != partnerContinent) multiplier *= 2f
            return baseYield * multiplier
        }

        val noForeignTradeRoutes = city.civ.hasUnique(UniqueType.NoForeignTradeRoutes)
        val partnerCities = city.civ.gameInfo.civilizations
            .filter { otherCiv ->
                otherCiv.isAlive() && (otherCiv == city.civ ||
                    (!noForeignTradeRoutes && !otherCiv.hasUnique(UniqueType.NoForeignTradeRoutes) &&
                        city.civ.knows(otherCiv) && city.civ.getDiplomacyManager(otherCiv)?.hasOpenBorders == true))
            }
            .flatMap { it.cities }
            .filter { it != city && isConnectedForTradeRoute(it) }
            .sortedByDescending { routeYieldFor(it) }
            .take(tradeSlots)

        for (partner in partnerCities) {
            stats.gold += routeYieldFor(partner)
        }

        city.forEachMatchingUnique(UniqueType.StatsFromTradeRoute) { unique ->
            stats.add(unique.stats)
        }
        val percentageStats = Stats()
        city.forEachMatchingUnique(UniqueType.StatPercentFromTradeRoutes) { unique ->
            percentageStats[Stat.valueOf(unique.params[1])] += unique.params[0].toFloat()
        }
        for ((stat) in stats) {
            stats[stat] *= percentageStats[stat].toPercent()
        }
        return stats
    }

    @Readonly
    private fun getStatsFromProduction(production: Float): Stats? {
        val currentName = city.cityConstructions.currentConstructionName() // Once: the queue can change between two reads
        if (Stat.isStat(currentName)) {
            val stats = Stats()
            val stat = Stat.valueOf(currentName)
            stats[stat] = production * getStatConversionRate(stat)
            return stats
        }
        return null
    }

    @Readonly
    fun getStatConversionRate(stat: Stat): Float {
        var conversionRate = 1 / 4f
        val conversionUnique = city.civ.getMatchingUniques(UniqueType.ProductionToStatConversionBonus).firstOrNull { it.params[0] == stat.name }
        if (conversionUnique != null) {
            conversionRate *= conversionUnique.params[1].toPercent()
        }
        return conversionRate
    }

    @Readonly
    private fun getStatPercentBonusesFromRailroad(): Stats? {
        val railroadImprovement = city.getRuleset().railroadImprovement
            ?: return null // for mods
        val techEnablingRailroad = railroadImprovement.techRequired
        // If we conquered enemy cities connected by railroad, but we don't yet have that tech,
        // we shouldn't get bonuses, it's as if the tracks are laid out but we can't operate them.
        if ( (techEnablingRailroad == null || city.civ.tech.isResearched(techEnablingRailroad))
                && (city.isCapital() || isConnectedToCapital(RoadStatus.Railroad)))
            return Stats(production = 25f)
        return null
    }

    @Readonly
    private fun getStatPercentBonusesFromPuppetCity(): Stats? {
        if (!city.isPuppet) return null
        return Stats(science = -25f, culture = -25f)
    }

    @Readonly
    fun getGrowthBonus(totalFood: Float): StatMap {
        val growthSources = StatMap()
        // "[amount]% growth [cityFilter]"
        city.forEachMatchingUnique(UniqueType.GrowthPercentBonus, city.state) { unique: Unique ->
            if (!city.matchesFilter(unique.params[1])) return@forEachMatchingUnique

            growthSources.add(
                unique.getSourceNameForUser(),
                Stats(food = unique.params[0].toFloat() / 100f * totalFood)
            )
        }
        return growthSources
    }

    @Readonly
    fun hasExtraAnnexUnhappiness(): Boolean {
        if (city.civ == city.foundingCivObject || city.isPuppet) return false
        return !city.containsBuildingUnique(UniqueType.RemovesAnnexUnhappiness)
    }

    @Readonly
    fun getStatsOfSpecialist(specialistName: String): Stats {
        val specialist = city.getRuleset().specialists[specialistName]
            ?: return Stats()
        @LocalState val stats = specialist.cloneStats()
        city.forEachMatchingUnique(UniqueType.StatsFromSpecialist, city.state) { unique: Unique ->
            if (city.matchesFilter(unique.params[1]))
                stats.add(unique.stats)
        }
        city.forEachMatchingUnique(UniqueType.StatsFromObject, city.state) { unique: Unique ->
            if (unique.params[1] == specialistName)
                stats.add(unique.stats)
        }
        return stats
    }

    @Readonly
    private fun getStatsFromSpecialists(specialists: Counter<String>): Stats {
        val stats = Stats()
        for ((key, value) in specialists.filter { it.value > 0 }.toList()) // avoid concurrent modification when calculating construction costs
            stats.add(getStatsOfSpecialist(key) * value)
        return stats
    }


    @Readonly
    private fun getStatsFromUniquesBySource(): StatTreeNode {
        @LocalState val sourceToStats = StatTreeNode()

        val cityStateStatsMultipliers = city.civ.getMatchingUniques(UniqueType.BonusStatsFromCityStates).toList()

        fun addUniqueStats(unique: Unique) {
            val stats = unique.stats.clone()
            if (unique.sourceObjectType==UniqueTarget.CityState)
                for (multiplierUnique in cityStateStatsMultipliers)
                    stats[Stat.valueOf(multiplierUnique.params[1])] *= multiplierUnique.params[0].toPercent()
            sourceToStats.addStats(stats, unique.getSourceNameForUser(), unique.sourceObjectName ?: "")
        }

        city.forEachMatchingUnique(UniqueType.StatsPerCity) { unique ->
            if (city.matchesFilter(unique.params[1]))
                addUniqueStats(unique)
        }

        // "[stats] per [amount] population [cityFilter]"
        city.forEachMatchingUnique(UniqueType.StatsPerPopulation) { unique ->
            if (city.matchesFilter(unique.params[2])) {
                val amountOfEffects = (city.population.population / unique.params[1].toInt()).toFloat()
                sourceToStats.addStats(unique.stats.times(amountOfEffects), unique.getSourceNameForUser(), unique.sourceObjectName ?: "")
            }
        }

        city.forEachMatchingUnique(UniqueType.StatsFromCitiesOnSpecificTiles) { unique ->
            if (city.getCenterTile().matchesTerrainFilter(unique.params[1], city.civ))
                addUniqueStats(unique)
        }



        return sourceToStats
    }

    @Pure
    private fun getStatPercentBonusesFromGoldenAge(isGoldenAge: Boolean): Stats? {
        if (!isGoldenAge) return null
        return Stats(production = 20f, culture = 20f)
    }

    @Readonly
    private fun getStatsPercentBonusesFromUniquesBySource(currentConstruction: IConstruction): StatTreeNode {
        @LocalState val sourceToStats = StatTreeNode()

        fun addUniqueStats(unique: Unique, stat: Stat, amount: Float) {
            val stats = Stats()
            stats.add(stat, amount)
            sourceToStats.addStats(stats, unique.getSourceNameForUser(), unique.sourceObjectName ?: "")
        }

        city.forEachMatchingUnique(UniqueType.StatPercentBonus) { unique -> 
            addUniqueStats(unique, Stat.valueOf(unique.params[1]), unique.params[0].toFloat())
        }


        city.forEachMatchingUnique(UniqueType.StatPercentBonusCities) { unique ->
            if (city.matchesFilter(unique.params[2]))
                addUniqueStats(unique, Stat.valueOf(unique.params[1]), unique.params[0].toFloat())
        }

        val uniquesToCheck =
            when {
                currentConstruction is BaseUnit ->
                    city.getMatchingUniques(UniqueType.PercentProductionUnits)
                currentConstruction is Building && currentConstruction.type != BuildingType.Building ->
                    city.getMatchingUniques(UniqueType.PercentProductionWonders)
                currentConstruction is Building && currentConstruction.type == BuildingType.Building ->
                    city.getMatchingUniques(UniqueType.PercentProductionBuildings)
                else -> emptySequence() // Science/Gold production
            }

        for (unique in uniquesToCheck) {
            if (constructionMatchesFilter(currentConstruction, unique.params[1])
                && city.matchesFilter(unique.params[2])
            )
                addUniqueStats(unique, Stat.Production, unique.params[0].toFloat())
        }


        city.forEachMatchingUnique(UniqueType.StatPercentFromReligionFollowers) { unique ->
            addUniqueStats(unique, Stat.valueOf(unique.params[1]),
                min(
                    unique.params[0].toFloat() * city.religion.getFollowersOfMajorityReligion(),
                    unique.params[2].toFloat()
                ))
        }

        if (currentConstruction is Building
            && city.civ.getCapital()?.cityConstructions?.isBuilt(currentConstruction.name) == true
        ) {
            city.forEachMatchingUnique(UniqueType.PercentProductionBuildingsInCapital) { unique ->
                addUniqueStats(unique, Stat.Production, unique.params[0].toFloat())
            }
        }

        return sourceToStats
    }

    @Readonly
    private fun getStatPercentBonusesFromUnitSupply(): Stats? {
        val supplyDeficit = city.civ.stats.getUnitSupplyDeficit()
        if (supplyDeficit > 0)
            return Stats(production = city.civ.stats.getUnitSupplyProductionPenalty())
        return null
    }

    @Readonly
    private fun constructionMatchesFilter(construction: IConstruction, filter: String): Boolean {
        val state = city.state
        if (construction is Building) return construction.matchesFilter(filter, state)
        if (construction is BaseUnit) return construction.matchesFilter(filter, state)
        return false
    }

    @Readonly
    fun isConnectedToCapital(roadType: RoadStatus): Boolean {
        if (city.civ.cities.size < 2) return false // first city!

        // Railroad, or harbor from railroad
        return if (roadType == RoadStatus.Railroad)
                city.isConnectedToCapital {
                    mediums ->
                    mediums.any { it.roadType == RoadStatus.Railroad }
                }
            else city.isConnectedToCapital()
    }

    @Readonly
    fun getRoadTypeOfConnectionToCapital(): RoadStatus {
        return city.civ.cache.citiesConnectedToCapitalToMediums[city]?.maxOfOrNull { it.roadType }
            ?: RoadStatus.None
    }

    @Readonly
    private fun getBuildingMaintenanceCosts(): Float {
        // Same here - will have a different UI display.
        var buildingsMaintenance = city.cityConstructions.getMaintenanceCosts() // this is AFTER the bonus calculation!
        if (!city.civ.isHuman()) {
            buildingsMaintenance *= city.civ.gameInfo.getDifficulty().aiBuildingMaintenanceModifier
        }

        return buildingsMaintenance
    }

    /** Civ IV-style city maintenance: distance from capital + number of cities, scaled by population. */
    @Readonly
    fun getCiv4CityMaintenance(): Float {
        val capital = city.civ.getCapital()
        val distanceToCapital = if (capital == null || capital == city) 0
        else city.getCenterTile().aerialDistanceTo(capital.getCenterTile())

        val pop = city.population.population
        val distanceMaintenance = if (city.civ.hasUnique(UniqueType.NoDistanceMaintenance)) 0f
        else kotlin.math.floor(distanceToCapital * (pop + 7) / 10f * 0.25f)
        val numCities = (city.civ.cities.size - 1).coerceAtLeast(0)
        val numCitiesMaintenance = kotlin.math.floor(numCities * (pop + 17) / 18f * 0.3f)
        return distanceMaintenance + numCitiesMaintenance
    }

    //endregion
    //region State-Changing Methods

    fun updateTileStats():Unit = timeThis("updateTileStats") {
        val stats = Stats()
        val workedTiles = city.tilesInRange.asSequence()
            .filter {
                city.location.toGridCoord() == it.position
                        || city.isWorked(it)
                        || it.owningCity == city && (it.getUnpillagedTileImprovement()
                    ?.hasUnique(UniqueType.TileProvidesYieldWithoutPopulation, it.stateThisTile) == true
                        || it.terrainHasUnique(UniqueType.TileProvidesYieldWithoutPopulation, it.stateThisTile))
            }
        for (tile in workedTiles) {
            if (tile.isBlockaded() && city.isWorked(tile)) {
                city.stopWorkingTile(tile)
                city.shouldReassignPopulation = true
                continue
            }
            val tileStats = tile.stats.getTileStats(city, city.civ)
            stats.add(tileStats)
        }
        statsFromTiles = stats
    }


    // needs to be a separate function because we need to know the global happiness state
    // in order to determine how much food is produced in a city!
    fun updateCityHappiness(statsFromBuildings: StatTreeNode,
                            statsFromSpecialists: Stats = getStatsFromSpecialists(city.population.getNewSpecialists()),
                            statsFromUniquesBySource: StatTreeNode = getStatsFromUniquesBySource()) {
        val civInfo = city.civ
        val newHappinessList = LinkedHashMap<String, Float>()
        if (civInfo.gameInfo.ruleset.modOptions.useCiv4LocalHappiness) {
            // Civ IV local happiness: 1 unhappy per citizen, base happy cap from difficulty,
            // +1 per connected luxury resource, plus buildings/religions/uniques.
            newHappinessList["Base"] = 4f
            newHappinessList["Population"] = -city.population.population.toFloat()
            if (city.whipAngerTurns > 0)
                newHappinessList["Whip anger"] = -1f
            if (city.draftAngerTurns > 0)
                newHappinessList["Draft anger"] = -3f

            val garrisonCount = city.getCenterTile().militaryUnits.size
            if (garrisonCount > 0) {
                var perGarrison = 0f
                city.forEachMatchingUnique(UniqueType.HappinessPerGarrisonedUnit) { unique ->
                    perGarrison += unique.params[0].toFloat()
                }
                if (perGarrison > 0f)
                    newHappinessList["Military Police"] = garrisonCount * perGarrison
            }

            if (civInfo.warWeariness.isNotEmpty()) {
                var activeWarWeariness = 0f
                for ((enemyName, wwPoints) in civInfo.warWeariness) {
                    val enemy = civInfo.gameInfo.getCivilizationOrNull(enemyName)
                    if (enemy != null && civInfo.isAtWarWith(enemy))
                        activeWarWeariness += wwPoints
                }
                if (activeWarWeariness > 0f) {
                    var wwModifier = 1f
                    city.forEachMatchingUnique(UniqueType.WarWearinessModifier) { unique ->
                        wwModifier += unique.params[0].toFloat() / 100f
                    }
                    val clampedModifier = wwModifier.coerceAtLeast(0f)
                    val wwUnhappiness = kotlin.math.floor(activeWarWeariness * city.population.population / 10f * clampedModifier)
                    if (wwUnhappiness > 0f)
                        newHappinessList["War Weariness"] = -wwUnhappiness
                }
            }

            if (city.civ != city.foundingCivObject) {
                val tileCulture = city.getCenterTile().tileCulture
                val totalCulture = tileCulture.values.sum()
                if (totalCulture > 0f) {
                    val ownCulture = tileCulture[city.civ.civName] ?: 0f
                    val foreignRatio = (totalCulture - ownCulture) / totalCulture
                    val motherlandUnhappiness = kotlin.math.floor(foreignRatio * city.population.population * 0.5f)
                    if (motherlandUnhappiness > 0f)
                        newHappinessList["Yearn for Motherland"] = -motherlandUnhappiness
                }
            }

            if (!civInfo.hasUnique(UniqueType.EmancipationUnhappinessPressure)) {
                val otherMajorCivs = civInfo.gameInfo.civilizations.filter {
                    it != civInfo && it.isMajorCiv && it.isAlive() && civInfo.knows(it)
                }
                if (otherMajorCivs.isNotEmpty()) {
                    val emancipationCivs = otherMajorCivs.count { it.hasUnique(UniqueType.EmancipationUnhappinessPressure) }
                    if (emancipationCivs > 0) {
                        val ratio = emancipationCivs.toFloat() / otherMajorCivs.size
                        val emancipationUnhappiness = kotlin.math.floor(ratio * city.population.population * 0.5f).coerceAtLeast(1f)
                        newHappinessList["We demand Emancipation!"] = -emancipationUnhappiness
                    }
                }
            }

            val luxuryCount = civInfo.getCivResourceSupply()
                .count { it.resource.resourceType == com.unciv.models.ruleset.tile.ResourceType.Luxury && it.amount > 0 }
            if (luxuryCount > 0)
                newHappinessList["Luxury resources"] = luxuryCount.toFloat()
        } else {
            val cityUnhappinessPercent = city.getMatchingUniques(UniqueType.UnhappinessFromCitiesPercentage)
                .sumOf { it.params[0].toInt() } / 100f
            newHappinessList["Cities"] = -3f * 0.25f * (1f + cityUnhappinessPercent)

            val specialists = city.population.getNewSpecialists().values.sum()
            val normalPop = (city.population.population - specialists).coerceAtLeast(0)
            val popUnhappinessPercent = city.getMatchingUniques(UniqueType.UnhappinessFromPopulationTypePercentageChange)
                .filter { it.params[1] == "Population" || it.params[1] == "All" }
                .sumOf { it.params[0].toInt() } / 100f
            val specialistUnhappinessPercent = city.getMatchingUniques(UniqueType.UnhappinessFromPopulationTypePercentageChange)
                .filter { it.params[1] == "Specialists" || it.params[1] == "Population" || it.params[1] == "All" }
                .sumOf { it.params[0].toInt() } / 100f
            newHappinessList["Population"] = -(normalPop * (1f + popUnhappinessPercent) + specialists * (1f + specialistUnhappinessPercent)) * 0.25f
        }

        val happinessFromSpecialists = statsFromSpecialists.happiness.toInt().toFloat()
        if (happinessFromSpecialists > 0) newHappinessList["Specialists"] = happinessFromSpecialists

        newHappinessList["Buildings"] = statsFromBuildings.totalStats.happiness.toInt().toFloat()

        newHappinessList["Tile yields"] = statsFromTiles.happiness

        val happinessBySource = statsFromUniquesBySource
        for ((source, stats) in happinessBySource.children)
            if (stats.totalStats.happiness != 0f) {
                if (!newHappinessList.containsKey(source)) newHappinessList[source] = 0f
                newHappinessList[source] = newHappinessList[source]!! + stats.totalStats.happiness
            }

        if (civInfo.isCiv4ReligionEnabled()) {
            val stateReligion = civInfo.civ4Religion.stateReligion
            if (stateReligion != null && stateReligion in city.presentReligions) {
                var stateRelHappiness = 1f
                city.forEachMatchingUnique(UniqueType.StateReligionHappiness) { unique ->
                    stateRelHappiness += unique.params[0].toFloat()
                }
                newHappinessList["State Religion"] = stateRelHappiness
            }
            if (city.presentReligions.isNotEmpty()) {
                var perRelHappiness = 0f
                city.forEachMatchingUnique(UniqueType.HappinessPerPresentReligion) { unique ->
                    perRelHappiness += unique.params[0].toFloat()
                }
                if (perRelHappiness != 0f) {
                    newHappinessList["Religions"] = perRelHappiness * city.presentReligions.size
                }
            }
        }
        // "[relativeAmount]% [Happiness]" scales the happiness this city produces, not its unhappiness (#16025)
        val happinessPercentBonus = statPercentBonusTree.totalStats.happiness
        if (happinessPercentBonus != 0f)
            for ((source, amount) in newHappinessList)
                if (amount > 0f) newHappinessList[source] = amount * happinessPercentBonus.toPercent()

        // we don't want to modify the existing happiness list because that leads
        // to concurrency problems if we iterate on it while changing
        happinessList = newHappinessList
    }

    @Readonly
    private fun getStatsFromSettledGreatPeople(): Stats {
        @LocalState val stats = Stats()
        if (city.settledGreatPeople.isEmpty()) return stats
        val ruleset = city.getRuleset()
        for ((gpName, count) in city.settledGreatPeople) {
            if (count <= 0) continue
            val gpUnit = ruleset.units[gpName] ?: continue
            for (unique in gpUnit.getMatchingUniques(UniqueType.SettleGreatPersonStats, city.state)) {
                stats.add(unique.stats * count.toFloat())
            }
        }
        return stats
    }

    private fun updateBaseStatList(statsFromBuildings: StatTreeNode, statsFromSpecialists: Stats,
                                   statsFromUniquesBySource: StatTreeNode) {
        val newBaseStatTree = StatTreeNode()

        // We don't edit the existing baseStatList directly, in order to avoid concurrency exceptions
        val newBaseStatList = StatMap()

        newBaseStatTree.addStats(Stats(
            science = city.population.population.toFloat(),
            production = city.population.getFreePopulation().toFloat()
        ), "Population")
        newBaseStatList["Tile yields"] = statsFromTiles
        newBaseStatList["Specialists"] = statsFromSpecialists
        val statsFromSettledGreatPeople = getStatsFromSettledGreatPeople()
        if (!statsFromSettledGreatPeople.isEmpty())
            newBaseStatList["Settled Great People"] = statsFromSettledGreatPeople
        newBaseStatList["Trade routes"] = getStatsFromTradeRoute()
        newBaseStatTree.children["Buildings"] = statsFromBuildings

        for ((source, stats) in newBaseStatList)
            newBaseStatTree.addStats(stats, source)

        newBaseStatTree.add(statsFromUniquesBySource)

        if (city.civ.isCiv4ReligionEnabled()) {
            val stateReligion = city.civ.civ4Religion.stateReligion
            val hasActiveHolyCity = city.holyCityOfReligions.isNotEmpty() &&
                (stateReligion == null || stateReligion in city.holyCityOfReligions)
            if (hasActiveHolyCity) {
                newBaseStatTree.addStats(Stats(culture = 5f), "Holy City")
            }
            var shrineGold = 0f
            city.forEachMatchingUnique(UniqueType.ShrineGoldForReligion) { unique ->
                val amount = unique.params[0].toFloat()
                val religionName = unique.params[1]
                var cityCount = 0
                for (civ in city.civ.gameInfo.civilizations) {
                    for (otherCity in civ.cities) {
                        if (religionName in otherCity.presentReligions) cityCount++
                    }
                }
                shrineGold += amount * cityCount
            }
            if (shrineGold != 0f) {
                newBaseStatTree.addStats(Stats(gold = shrineGold), "Shrine")
            }
        }

        baseStatTree = newBaseStatTree
    }
    
    @Readonly
    private fun getStatPercentBonusList(currentConstruction: IConstruction): StatTreeNode = timeThis("CityStats.getStatPercentBonusList") {
        @LocalState val newStatsBonusTree = StatTreeNode()

        newStatsBonusTree.addStats(getStatPercentBonusesFromGoldenAge(city.civ.goldenAges.isGoldenAge()),"Golden Age")
        newStatsBonusTree.addStats(getStatPercentBonusesFromRailroad(), "Railroad")
        newStatsBonusTree.addStats(getStatPercentBonusesFromPuppetCity(), "Puppet City")
        newStatsBonusTree.addStats(getStatPercentBonusesFromUnitSupply(), "Unit Supply")
        newStatsBonusTree.add(getStatsPercentBonusesFromUniquesBySource(currentConstruction))
        
        for (building in city.cityConstructions.getBuiltBuildings())
            newStatsBonusTree.addStats(building.getStatPercentageBonuses(city),
                "Buildings", building.name)


        if (DebugUtils.SUPERCHARGED) {
            val stats = Stats()
            for (stat in Stat.entries) stats[stat] = 10000f
            newStatsBonusTree.addStats(stats, "Supercharged")
        }
        return newStatsBonusTree
    }
    
    private fun updateStatPercentBonusList(currentConstruction: IConstruction){
        statPercentBonusTree = getStatPercentBonusList(currentConstruction)
    }

    fun update(currentConstruction: IConstruction = city.cityConstructions.getCurrentConstruction(),
               updateTileStats:Boolean = true,
               updateCivStats:Boolean = true,
               calculateGrowthModifiers:Boolean = true): Unit = timeThis<Unit>("CityStats.update") {

        if (updateTileStats) updateTileStats()

        // We need to compute Tile yields before happiness

        val statsFromBuildings = city.cityConstructions.getStats() // this is performance heavy, so calculate once
        // Also performance-heavy, and previously computed twice with identical inputs (once inside
        // updateBaseStatList, once inside updateCityHappiness) - only baseStatTree is assigned between
        // the two, and neither reads it. Compute once and pass down.
        val statsFromSpecialists = getStatsFromSpecialists(city.population.getNewSpecialists())
        val statsFromUniquesBySource = getStatsFromUniquesBySource()
        updateBaseStatList(statsFromBuildings, statsFromSpecialists, statsFromUniquesBySource)
        // Percent bonuses first, so "[relativeAmount]% [Happiness]" can apply to city happiness (#16025)
        updateStatPercentBonusList(currentConstruction)
        updateCityHappiness(statsFromBuildings, statsFromSpecialists, statsFromUniquesBySource)

        updateFinalStatList(currentConstruction, calculateGrowthModifiers) // again, we don't edit the existing currentCityStats directly, in order to avoid concurrency exceptions

        val newCurrentCityStats = Stats()
        for (stat in finalStatList.values) newCurrentCityStats.add(stat)
        currentCityStats = newCurrentCityStats

        if (updateCivStats) city.civ.updateStatsForNextTurn()
    }

    private fun updateFinalStatList(currentConstruction: IConstruction, calculateGrowthModifiers: Boolean = true) {
        val newFinalStatList = StatMap() // again, we don't edit the existing currentCityStats directly, in order to avoid concurrency exceptions

        for ((key, value) in baseStatTree.children)
            newFinalStatList[key] = value.totalStats.clone()

        val statPercentBonusesSum = statPercentBonusTree.totalStats

        for (entry in newFinalStatList.values)
            entry.production *= statPercentBonusesSum.production.toPercent()

        // We only add the 'extra stats from production' AFTER we calculate the production INCLUDING BONUSES
        val statsFromProduction = getStatsFromProduction(newFinalStatList.values.map { it.production }.sum())
        if (statsFromProduction != null && !statsFromProduction.isEmpty()) {
            baseStatTree = StatTreeNode().apply {
                children.putAll(baseStatTree.children)
                addStats(statsFromProduction, "Production")
            } // concurrency-safe addition
            newFinalStatList["Construction"] = statsFromProduction
        }

        for (entry in newFinalStatList.values) {
            entry.gold *= statPercentBonusesSum.gold.toPercent()
            entry.culture *= statPercentBonusesSum.culture.toPercent()
            entry.food *= statPercentBonusesSum.food.toPercent()
            entry.faith *= statPercentBonusesSum.faith.toPercent()
        }

        // AFTER we've gotten all the gold stats figured out, only THEN do we plonk that gold into Science
        if (city.getRuleset().modOptions.hasUnique(UniqueType.ConvertGoldToScience)) {
            val totalGold = newFinalStatList.values.sumOf { it.gold.toDouble() }
            val scienceConverted = (totalGold * city.civ.tech.goldPercentConvertedToScience).toInt().toFloat()
            if (scienceConverted > 0) // Don't want you converting negative gold to negative science yaknow
                newFinalStatList["Gold -> Science"] = Stats(science = scienceConverted, gold = -scienceConverted)

            val cultureConverted = (totalGold * city.civ.tech.goldPercentConvertedToCulture).toInt().toFloat()
            if (cultureConverted > 0)
                newFinalStatList["Gold -> Culture"] = Stats(culture = cultureConverted, gold = -cultureConverted)
        }
        for (entry in newFinalStatList.values) {
            entry.science *= statPercentBonusesSum.science.toPercent()
        }

        for ((unique, statToBeRemoved) in city.getMatchingUniques(UniqueType.NullifiesStat)
            .map { it to Stat.valueOf(it.params[0]) }
            .distinct()
        ) {
            val removedAmount = newFinalStatList.values.sumOf { it[statToBeRemoved].toDouble() }

            newFinalStatList.add(
                unique.getSourceNameForUser(),
                Stats().apply { this[statToBeRemoved] = -removedAmount.toFloat() }
            )
        }

        /* Okay, food calculation is complicated.
        First we see how much food we generate. Then we apply production bonuses to it.
        Up till here, business as usual.
        Then, we deduct food eaten (from the total produced).
        Now we have the excess food, to which "growth" modifiers apply
        Some policies have bonuses for growth only, not general food production. */

        val foodEaten = calcFoodEaten()
        newFinalStatList["Population"]!!.food -= foodEaten

        if (city.civ.gameInfo.ruleset.modOptions.hasUnique(UniqueType.CityHealthMode)) {
            val excessUnhealthiness = city.getHealthBreakdown().excessUnhealthiness
            if (excessUnhealthiness > 0) {
                newFinalStatList["Unhealthiness"] = Stats(food = -excessUnhealthiness.toFloat())
            }
        }

        var totalFood = newFinalStatList.values.map { it.food }.sum()

        // Apply growth modifier only when positive food
        if (totalFood > 0 && calculateGrowthModifiers) {
            // Since growth bonuses are special, (applied afterwards) they will be displayed separately in the user interface as well.
            // All bonuses except We Love The King do apply even when unhappy
            val growthBonuses = getGrowthBonus(totalFood)
            for (growthBonus in growthBonuses) {
                newFinalStatList.add("[${growthBonus.key}] ([Growth])", growthBonus.value)
            }
            if (city.isWeLoveTheKingDayActive() && city.civ.getHappiness() >= 0) {
                // We Love The King Day +25%, only if not unhappy
                val weLoveTheKingFood = Stats(food = totalFood / 4)
                newFinalStatList.add("We Love The King Day", weLoveTheKingFood)
            }
            // recalculate only when all applied - growth bonuses are not multiplicative
            // bonuses can allow a city to grow even with -100% unhappiness penalty, this is intended
            totalFood = newFinalStatList.values.map { it.food }.sum()
        }

        val buildingsMaintenance = getBuildingMaintenanceCosts() // this is AFTER the bonus calculation!
        newFinalStatList["Maintenance"] = Stats(gold = -buildingsMaintenance.toInt().toFloat())

        val civ4Maintenance = getCiv4CityMaintenance()
        if (civ4Maintenance > 0f)
            newFinalStatList["City Maintenance"] = Stats(gold = -civ4Maintenance)

        if (canConvertFoodToProduction(totalFood, currentConstruction)) {
            newFinalStatList["Excess food to production"] =
                Stats(production = getProductionFromExcessiveFood(totalFood), food = -totalFood)
        }

        val growthNullifyingUnique = city.getMatchingUniques(UniqueType.NullifiesGrowth).firstOrNull()
        if (growthNullifyingUnique != null) {
            // Does not nullify negative growth (starvation)
            val currentGrowth = newFinalStatList.values.sumOf { it[Stat.Food].toDouble() }
            if (currentGrowth > 0)
                newFinalStatList.add(
                    growthNullifyingUnique.getSourceNameForUser(),
                    Stats(food = -currentGrowth.toFloat())
                )
        }

        if (city.isInResistance() || city.civ.isInAnarchy())
            newFinalStatList.clear()  // NOPE

        if (!city.civ.isInAnarchy() && newFinalStatList.values.map { it.production }.sum() < 1)  // Minimum production for things to progress
            newFinalStatList["Production"] = Stats(production = 1f)
        finalStatList = newFinalStatList
    }

    @Readonly
    fun canConvertFoodToProduction(food: Float, currentConstruction: IConstruction): Boolean {
        return (food > 0
            && currentConstruction is INonPerpetualConstruction
            && currentConstruction.hasUnique(UniqueType.ConvertFoodToProductionWhenConstructed))
    }

    /**
     * Calculate the conversion of the excessive food to production when
     * [UniqueType.ConvertFoodToProductionWhenConstructed] is at front of the build queue
     * @param food is amount of excess Food generates this turn
     * See for details: https://civilization.fandom.com/wiki/Settler_(Civ5)
     * @see calcFoodEaten as well for Food consumed this turn
     */
    @Pure
    fun getProductionFromExcessiveFood(food : Float): Float {
        return if (food >= 4.0f ) 2.0f + (food / 4.0f).toInt()
          else if (food >= 2.0f ) 2.0f
          else if (food >= 1.0f ) 1.0f
        else 0.0f
    }

    @Readonly
    private fun calcFoodEaten(): Float {
        var foodEatenBySpecialists = 2f * city.population.getNumberOfSpecialists()
        var foodEaten = city.population.population.toFloat() * 2 - foodEatenBySpecialists

        foodEaten += foodEatenBySpecialists

        city.forEachMatchingUnique(UniqueType.FoodConsumptionByPopulation) { unique ->
            if (city.matchesFilter(unique.params[2])) {
                val foodEatenByPopulationFilter = 2f * city.population.getPopulationFilterAmount(unique.params[1])
                foodEaten -= foodEatenByPopulationFilter * (1f - unique.params[0].toPercent())
            }
        }
        
        return foodEaten
    }

    //endregion
}
