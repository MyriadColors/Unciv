package com.unciv.logic.battle

import com.unciv.Constants
import com.unciv.UncivGame
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.map.GridCoord
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.TestGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(BaseTestRunner::class)
class TargetHelperTest {
    private lateinit var attackerCiv: Civilization
    private lateinit var defenderCiv: Civilization

    private var defaultWarriorMovePoints = 2f
    private var movementLeftAfterMovingToAttackTile = 2f

    private val testGame = TestGame()

    @Before
    fun setUp() {
        UncivGame.Current.settings.useAStarPathfinding = true
        testGame.ruleset.modOptions.uniques.remove(com.unciv.models.ruleset.unique.UniqueType.Civ4StackCombat.text)
        testGame.ruleset.units["Warrior"] = com.unciv.models.ruleset.unit.BaseUnit().apply {
            name = "Warrior"
            unitType = "Sword"
            strength = 8
            movement = 2
            cost = 15
            setRuleset(testGame.ruleset)
        }
        testGame.ruleset.units["Archer"] = com.unciv.models.ruleset.unit.BaseUnit().apply {
            name = "Archer"
            unitType = "Archery"
            strength = 5
            rangedStrength = 7
            range = 2
            movement = 2
            cost = 25
            setRuleset(testGame.ruleset)
        }
        testGame.makeHexagonalMap(6)
        attackerCiv = testGame.addCiv()
        defenderCiv = testGame.addCiv()

        attackerCiv.diplomacyFunctions.makeCivilizationsMeet(defenderCiv)
        attackerCiv.diplomacy[defenderCiv.civName]?.declareWar()
    }

    @Test
    fun `should retrieve city bombardable tiles`() {
        // given
        val attackerCity = testGame.addCity(attackerCiv, testGame.getTile(GridCoord.Zero))

        testGame.addUnit("Warrior", attackerCiv, testGame.getTile(GridCoord.Zero)) // own unit in own city, not bombardable
        testGame.addUnit("Warrior", attackerCiv, testGame.getTile(1,0)) // own unit in own city range, not bombardable
        testGame.addUnit("Warrior", attackerCiv, testGame.getTile(3,3)) // own unit outside city range, not bombardable
        testGame.addUnit("Warrior", defenderCiv, testGame.getTile(1,1)) // enemy unit inside city range, bombardable
        testGame.addUnit("Warrior", defenderCiv, testGame.getTile(-3,-3)) // enemy unit outside city range, not bombardable

        val tile = testGame.setTileTerrain(GridCoord(-2, -1), Constants.coast)
        testGame.addTileToCity(attackerCity, tile)
        testGame.addUnit("Submarine", defenderCiv, tile) // enemy unit inside city range, invisible, not bombardable

        // when
        val bombardableTiles = TargetHelper.getBombardableTiles(attackerCity)

        // then
        assertEquals(1, bombardableTiles.toList().size)
        assertTrue(bombardableTiles.contains(testGame.getTile(1,1)))
    }

    @Test
    fun `should get attackable tile when melee next to enemy unit`() {
        // given
        val attackFromTile = testGame.getTile(GridCoord.Zero)
        val attackedTile = testGame.getTile(1,0)
        val attackerUnit = testGame.addUnit("Warrior", attackerCiv, attackFromTile)
        attackerUnit.currentMovement = defaultWarriorMovePoints
        testGame.addUnit("Warrior", defenderCiv, attackedTile)

        // when
        val attackableEnemies = TargetHelper.getAttackableEnemies(attackerUnit, attackerUnit.movement.getDistanceToTiles())

        // then
        assertEquals(1, attackableEnemies.toList().size)
        val attackableEnemy = attackableEnemies[0]
        assertEquals(attackFromTile, attackableEnemy.tileToAttackFrom)
        assertEquals(attackedTile, attackableEnemy.tileToAttack)
        assertEquals(defaultWarriorMovePoints, attackableEnemy.movementLeftAfterMovingToAttackTile)
    }

    @Test
    fun `should get no attackable tiles when unit next to allied unit`() {
        // given
        val attackFromTile = testGame.getTile(GridCoord.Zero)
        val attackedTile = testGame.getTile(1,0)
        val attackerUnit = testGame.addUnit("Warrior", attackerCiv, attackFromTile)
        attackerUnit.currentMovement = defaultWarriorMovePoints
        testGame.addUnit("Warrior", attackerCiv, attackedTile)

        // when
        val attackableEnemies = TargetHelper.getAttackableEnemies(attackerUnit, attackerUnit.movement.getDistanceToTiles())

        // then
        assertTrue(attackableEnemies.isEmpty())
    }

    @Test
    fun `should get attackable tile when melee enemy reachable`() {
        // given
        val attackFromTile = testGame.getTile(GridCoord.Zero)
        val attackedTile = testGame.getTile(2,0)  // move one tile -> melee next to each other -> attack
        val attackerUnit = testGame.addUnit("Warrior", attackerCiv, attackFromTile)
        attackerUnit.currentMovement = defaultWarriorMovePoints
        testGame.addUnit("Warrior", defenderCiv, attackedTile)

        // when
        val attackableEnemies = TargetHelper.getAttackableEnemies(attackerUnit, attackerUnit.movement.getDistanceToTiles())

        // then
        assertEquals(3, attackableEnemies.toList().size)
        val attackableEnemy = attackableEnemies.first { it.tileToAttackFrom == testGame.getTile(1,0) }
        assertEquals(testGame.getTile(1,0), attackableEnemy.tileToAttackFrom) // the attacker unit has moved...
        assertEquals(attackedTile, attackableEnemy.tileToAttack)
        assertEquals(defaultWarriorMovePoints - 1, attackableEnemy.movementLeftAfterMovingToAttackTile) // ...and thus when attacking has one fewer move point
    }

    @Test
    fun `should get no attackable tiles when melee enemy out of reach`() {
        // given
        val attackFromTile = testGame.getTile(GridCoord.Zero)
        val attackedTile = testGame.getTile(3,0)  // out of reach
        val attackerUnit = testGame.addUnit("Warrior", attackerCiv, attackFromTile)
        attackerUnit.currentMovement = defaultWarriorMovePoints
        testGame.addUnit("Warrior", defenderCiv, attackedTile)

        // when
        val attackableEnemies = TargetHelper.getAttackableEnemies(attackerUnit, attackerUnit.movement.getDistanceToTiles())

        // then
        assertTrue(attackableEnemies.isEmpty())
    }

    @Test
    fun `should get attackable tiles when ranged next to melee enemy unit with ZOC`() {
        // given
        val attackerTile = testGame.getTile(GridCoord.Zero)
        val attackedTile = testGame.getTile(1,0)
        val attackerUnit = testGame.addUnit("Archer", attackerCiv, attackerTile)
        attackerUnit.currentMovement = movementLeftAfterMovingToAttackTile
        testGame.addUnit("Warrior", defenderCiv, attackedTile)

        /*  _____         _____         _____
        *  /     \       /     \       /     \          Legend:
        * /       \_____/  ZOC  \_____/       \         A-O: Archer, attacker
        * \       /     \       /     \       /         W-1: Warrior enemy
        *  \_____/  W-1  \_____/   X   \_____/          ZOC: Zone of Control from W-1
        *  /     \       /     \       /     \          X: possible expected tile movements
        * /       \_____/  A-0  \_____/       \
        * \       /     \   X   /     \       /
        *  \_____/  ZOC  \__ __/   X   \_____/
        *  /     \       /     \       /     \
        * /       \_____/   X   \_____/       \
        * \       /     \       /     \       /
        *  \_____/       \_____/       \_____/
        *        \       /     \       /
        *         \_____/       \_____/
        */


        // when
        val attackableEnemies = TargetHelper.getAttackableEnemies(attackerUnit, attackerUnit.movement.getDistanceToTiles())

        // then
        assertEquals(4, attackableEnemies.toList().size)
        assertTrue(attackableEnemies.contains(AttackableTile(attackerTile, attackedTile, movementLeftAfterMovingToAttackTile, MapUnitCombatant(testGame.getTile(1, 0).militaryUnits.first()))))
        assertTrue(attackableEnemies.any { it.tileToAttackFrom == testGame.getTile(-1, 1) && it.tileToAttack == attackedTile && it.movementLeftAfterMovingToAttackTile == movementLeftAfterMovingToAttackTile - 1 })
        assertTrue(attackableEnemies.any { it.tileToAttackFrom == testGame.getTile(-1, -1) && it.tileToAttack == attackedTile && it.movementLeftAfterMovingToAttackTile == movementLeftAfterMovingToAttackTile - 1 })
        assertTrue(attackableEnemies.any { it.tileToAttackFrom == testGame.getTile(-1, 0) && it.tileToAttack == attackedTile && it.movementLeftAfterMovingToAttackTile == movementLeftAfterMovingToAttackTile - 1 })
    }

    @Test
    fun `should get attackable tiles when ranged already in range to enemy unit`() {
        // given
        val tileToAttackFrom = testGame.getTile(-1,0)
        val tileToAttack = testGame.getTile(1,0)
        val attackerUnit = testGame.addUnit("Archer", attackerCiv, tileToAttackFrom)
        attackerUnit.currentMovement = movementLeftAfterMovingToAttackTile
        val combatant = MapUnitCombatant(testGame.addUnit("Warrior", defenderCiv, tileToAttack))

        /*  _____         _____         _____
        *  /     \       /     \       /     \          Legend:
        * /       \_____/       \_____/       \         A-O: Archer, attacker
        * \       /     \       /     \       /         W-1: Warrior enemy
        *  \_____/  W-1  \_____/   X   \_____/          X: possible expected tile movements
        *  /     \       /     \       /     \
        * /       \_____/   X   \_____/       \
        * \       /     \       /     \       /
        *  \_____/       \__ __/  A-0  \_____/
        *  /     \       /     \   X   /     \
        * /       \_____/   X   \_____/       \
        * \       /     \       /     \       /
        *  \_____/       \_____/       \_____/
        *        \       /     \       /
        *         \_____/       \_____/
        */


        // when
        val attackableEnemies = TargetHelper.getAttackableEnemies(attackerUnit, attackerUnit.movement.getDistanceToTiles())

        // then
        assertEquals(6, attackableEnemies.toList().size)
        assertTrue(attackableEnemies.contains(AttackableTile(tileToAttackFrom, tileToAttack, movementLeftAfterMovingToAttackTile, combatant)))
        assertTrue(attackableEnemies.contains(AttackableTile(testGame.getTile(0,1), tileToAttack, movementLeftAfterMovingToAttackTile-1, combatant)))
        assertTrue(attackableEnemies.contains(AttackableTile(testGame.getTile(0,-1), tileToAttack, movementLeftAfterMovingToAttackTile-1, combatant)))
        assertTrue(attackableEnemies.contains(AttackableTile(testGame.getTile(GridCoord.Zero), tileToAttack, movementLeftAfterMovingToAttackTile-1, combatant)))
    }

    @Test
    fun `should get attackable tiles when ranged movable in range to enemy unit`() {
        // given
        val attackerTile = testGame.getTile(-2,0)
        val attackedTile = testGame.getTile(1,0)
        val attackerUnit = testGame.addUnit("Archer", attackerCiv, attackerTile)
        testGame.addUnit("Warrior", attackerCiv, testGame.getTile(0,1)) // otherwise the archer cannot see the enemy warrior
        attackerUnit.currentMovement = movementLeftAfterMovingToAttackTile
        testGame.addUnit("Warrior", defenderCiv, attackedTile)

        /*  _____         _____         _____
        *  /     \       /     \       /     \          Legend:
        * /       \_____/       \_____/       \         A-O: Archer, attacker
        * \       /     \       /     \       /         W-0: Warrior, allied to archer
        *  \_____/  W-1  \_____/  W-0  \_____/          W-1: Warrior, defender
        *  /     \       /     \       /     \          X: possible expected tile movements
        * /       \_____/       \_____/       \
        * \       /     \       /     \       /
        *  \_____/       \__ __/   X   \_____/
        *  /     \       /     \       /     \
        * /       \_____/       \_____/  A-0  \
        * \       /     \       /     \       /
        *  \_____/       \_____/       \_____/
        *        \       /     \       /
        *         \_____/       \_____/
        */


        // when
        val attackableEnemies = TargetHelper.getAttackableEnemies(attackerUnit, attackerUnit.movement.getDistanceToTiles())

        // then
        assertEquals(3, attackableEnemies.toList().size)
        val attackableEnemyMovingThenFiring = attackableEnemies.first { it.tileToAttackFrom == testGame.getTile(-1,0) }
        assertEquals(testGame.getTile(-1,0), attackableEnemyMovingThenFiring.tileToAttackFrom)
        assertEquals(attackedTile, attackableEnemyMovingThenFiring.tileToAttack)
        assertEquals(movementLeftAfterMovingToAttackTile - 1, attackableEnemyMovingThenFiring.movementLeftAfterMovingToAttackTile)
    }

    @Test
    fun `should get no attackable tiles when enemy unit is out of sight`() {
        // given
        val attackerTile = testGame.getTile(-2,0)
        val attackedTile = testGame.getTile(1,0)
        val attackerUnit = testGame.addUnit("Archer", attackerCiv, attackerTile) // two title radius sight -> cannot see enemy warrior
        attackerUnit.currentMovement = movementLeftAfterMovingToAttackTile
        testGame.addUnit("Warrior", defenderCiv, attackedTile)

        /*  _____         _____         _____
        *  /     \       /     \       /     \          Legend:
        * /       \_____/       \_____/       \         A-O: Archer, attacker
        * \       /     \       /     \       /         W-1: defender warrior
        *  \_____/  W-1  \_____/       \_____/
        *  /     \       /     \       /     \
        * /       \_____/       \_____/       \
        * \       /     \       /     \       /
        *  \_____/       \__ __/       \_____/
        *  /     \       /     \       /     \
        * /       \_____/       \_____/  A-0  \
        * \       /     \       /     \       /
        *  \_____/       \_____/       \_____/
        *        \       /     \       /
        *         \_____/       \_____/
        */


        // when
        val attackableEnemies = TargetHelper.getAttackableEnemies(attackerUnit, attackerUnit.movement.getDistanceToTiles())

        // then
        assertTrue(attackableEnemies.isEmpty())
    }

    @Test
    fun `should get no attackable tiles when terrain obstacle`() {
        // given
        for (y in -1..1) {
            testGame.setTileFeatures(GridCoord(0, y), Constants.hill)
        }
        testGame.setTileFeatures(GridCoord(1, 1), Constants.hill)
        testGame.setTileFeatures(GridCoord(1, -1), Constants.hill)

        val attackerTile = testGame.getTile(-1,0)
        val attackedTile = testGame.getTile(1,0)
        val attackerUnit = testGame.addUnit("Archer", attackerCiv, attackerTile)
        attackerUnit.currentMovement = movementLeftAfterMovingToAttackTile
        testGame.addUnit("Warrior", defenderCiv, attackedTile)

        /*  _____         _____         _____
        *  /     \       /     \       /     \          Legend:
        * /       \_____/   H   \_____/       \         A-O: Archer, attacker
        * \       /     \       /     \       /         W-1: defender warrior
        *  \_____/  W-1  \_____/       \_____/          H: hill
        *  /     \       /     \       /     \
        * /       \_____/   H   \_____/       \
        * \       /     \       /     \       /
        *  \_____/   H   \__ __/  A-0  \_____/
        *  /     \       /     \       /     \
        * /       \_____/       \_____/       \
        * \       /     \       /     \       /
        *  \_____/       \_____/       \_____/
        *        \       /     \       /
        *         \_____/       \_____/
        */


        // when
        val attackableEnemies = TargetHelper.getAttackableEnemies(attackerUnit, attackerUnit.movement.getDistanceToTiles())

        // then
        assertTrue(attackableEnemies.isEmpty())
    }

    @Test
    fun `should get no attackable tiles when has cannot attack unique`() {
        // given
        val attackerUnit = testGame.addDefaultMeleeUnitWithUniques(attackerCiv, testGame.getTile(GridCoord.Zero), "Cannot attack")
        attackerUnit.currentMovement = 2f
        testGame.addUnit("Warrior", defenderCiv, testGame.getTile(1,0))

        // when
        val attackableEnemies = TargetHelper.getAttackableEnemies(attackerUnit, attackerUnit.movement.getDistanceToTiles())

        // then
        assertTrue(attackableEnemies.isEmpty())
    }

    @Test
    fun `should get attackable tile in own territory when can only attack your tiles`() {
        // given
        val attackFromTile = testGame.getTile(GridCoord.Zero)
        val attackedTile = testGame.getTile(1,0)
        testGame.addCity(attackerCiv, attackFromTile)
        val attackerUnit = testGame.addDefaultMeleeUnitWithUniques(attackerCiv, attackFromTile, "Can only attack [your] tiles")
        testGame.addUnit("Warrior", defenderCiv, attackedTile)

        // when
        val attackableEnemies = TargetHelper.getAttackableEnemies(attackerUnit, attackerUnit.movement.getDistanceToTiles())

        // then
        assertEquals(1, attackableEnemies.size)
        assertEquals(attackFromTile, attackableEnemies[0].tileToAttackFrom)
        assertEquals(attackedTile, attackableEnemies[0].tileToAttack)
    }

    @Test
    fun `should get attackable tile in own territory when can only attack friendly tiles`() {
        // given
        val attackFromTile = testGame.getTile(GridCoord.Zero)
        val attackedTile = testGame.getTile(1,0)
        testGame.addCity(attackerCiv, attackFromTile)
        val attackerUnit = testGame.addDefaultMeleeUnitWithUniques(attackerCiv, attackFromTile, "Can only attack [Friendly] tiles")
        testGame.addUnit("Warrior", defenderCiv, attackedTile)

        // when
        val attackableEnemies = TargetHelper.getAttackableEnemies(attackerUnit, attackerUnit.movement.getDistanceToTiles())

        // then
        assertEquals(1, attackableEnemies.size)
        assertEquals(attackFromTile, attackableEnemies[0].tileToAttackFrom)
        assertEquals(attackedTile, attackableEnemies[0].tileToAttack)
    }

    @Test
    fun `should get no attackable tiles in enemy territory when can only attack your tiles`() {
        // given
        val attackedTile = testGame.getTile(1,0)
        testGame.addCity(defenderCiv, testGame.getTile(2,0))
        val attackerUnit = testGame.addDefaultMeleeUnitWithUniques(attackerCiv, testGame.getTile(GridCoord.Zero), "Can only attack [your] tiles")
        testGame.addUnit("Warrior", defenderCiv, attackedTile)

        // when
        val attackableEnemies = TargetHelper.getAttackableEnemies(attackerUnit, attackerUnit.movement.getDistanceToTiles())

        // then
        assertTrue(attackableEnemies.isEmpty())
    }
}
