package com.unciv.logic.civilization.diplomacy

import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.TestGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(BaseTestRunner::class)
class CityStateGreatPersonGiftTests {
    /**
     * BasicSquare is a Civ IV ruleset and has no Great Admiral, so build the water Great Person
     * the gift logic needs on top of an existing water unit type.
     */
    private fun TestGame.createWaterGreatPerson(): BaseUnit =
        createBaseUnit("Submarine", "Great Person - [Naval]", "Unbuildable", "Cannot attack", "Uncapturable")

    @Test
    fun `landlocked civ is not gifted a water Great Person`() {
        val game = TestGame()
        game.makeHexagonalMap(4)
        val waterGreatPerson = game.createWaterGreatPerson()
        game.ruleset.units.entries.removeIf {
            it.value.isGreatPerson && it.key !in setOf(waterGreatPerson.name, "Great Engineer")
        }

        val patron = game.addCiv()
        val cityState = game.addCiv(cityStateType = "Cultured")
        game.addCity(patron, game.getTile(0, 0))
        game.addCity(cityState, game.getTile(3, 0))
        cityState.diplomacyFunctions.makeCivilizationsMeet(patron)

        cityState.cityStateFunctions.giveGreatPersonToPatron(patron)

        val gifted = patron.units.getCivUnits().single()
        assertEquals("Great Engineer", gifted.name)
    }

    @Test
    fun `water Great Person gift spawns at a coastal city even when a landlocked city is closer`() {
        val game = TestGame()
        game.makeHexagonalMap(6)
        val waterGreatPerson = game.createWaterGreatPerson()
        game.ruleset.units.entries.removeIf {
            it.value.isGreatPerson && it.key != waterGreatPerson.name
        }

        // Make (-3, 0) coastal by turning its neighbor (-4, 0) into Coast
        val coastTile = game.getTile(-4, 0)
        coastTile.baseTerrain = "Coast"
        coastTile.setTransients()

        val patron = game.addCiv()
        val cityState = game.addCiv(cityStateType = "Cultured")
        game.addCity(patron, game.getTile(0, 0)) // closer to CS, landlocked
        val coastalCity = game.addCity(patron, game.getTile(-3, 0)) // farther from CS, coastal
        game.addCity(cityState, game.getTile(4, 0))
        cityState.diplomacyFunctions.makeCivilizationsMeet(patron)

        assertTrue(coastalCity.isNaval())
        cityState.cityStateFunctions.giveGreatPersonToPatron(patron)

        val gifted = patron.units.getCivUnits().single()
        assertEquals(waterGreatPerson.name, gifted.name)
        assertEquals(coastalCity.getCenterTile(), gifted.getTile())
    }
}
