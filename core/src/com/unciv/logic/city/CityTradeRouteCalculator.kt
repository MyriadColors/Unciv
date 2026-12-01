package com.unciv.logic.city

import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.stats.Stat
import com.unciv.models.stats.Stats
import com.unciv.ui.components.extensions.toPercent
import yairm210.purity.annotations.Readonly

internal object CityTradeRouteCalculator {

    @Readonly
    fun isConnectedForTradeRoute(city: City, partner: City): Boolean {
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
    fun getTradeRouteSlots(city: City): Int {
        var slots = 1
        city.forEachMatchingUnique(UniqueType.AdditionalTradeRoutes) { unique ->
            if (city.matchesFilter(unique.params[1]))
                slots += unique.params[0].toInt()
        }
        return slots.coerceAtLeast(1)
    }

    fun getStatsFromTradeRoute(city: City): Stats {
        val stats = Stats()
        val tradeSlots = getTradeRouteSlots(city)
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
            .filter { it != city && isConnectedForTradeRoute(city, it) }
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
}
