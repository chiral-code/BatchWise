package io.github.wellnoted.batchwise.core.importing

import io.github.wellnoted.batchwise.core.units.MeasureUnit
import kotlin.test.Test
import kotlin.test.assertEquals

/** Ways real recipe sites write amounts that are easy to misread, each of which would scale and shop wrongly. */
class IngredientLineEdgeCasesTest {
    private fun check(line: String, amount: Double?, unit: MeasureUnit?, name: String) {
        val r = IngredientLineParser.parse(line)
        assertEquals(amount, r.quantity, "amount of '$line'")
        assertEquals(unit, r.unit, "unit of '$line'")
        assertEquals(name, r.name, "name of '$line'")
        assertEquals(line, r.sourceText)
    }

    @Test
    fun aHyphenatedMixedNumberIsNotARange() {
        check("1-1/2 cups flour", 1.5, MeasureUnit.CUP, "flour")
        check("2 - 1/4 tsp salt", 2.25, MeasureUnit.TSP, "salt")
        check("1-½ cups milk", 1.5, MeasureUnit.CUP, "milk")
        // Real ranges stay ranges: the middle.
        check("2-3 cups stock", 2.5, MeasureUnit.CUP, "stock")
        check("1/4-1/2 tsp chili flakes", 0.375, MeasureUnit.TSP, "chili flakes")
        check("1/2 to 1 cup water", 0.75, MeasureUnit.CUP, "water")
        check("1 to 1 1/2 lb chicken", 1.25, MeasureUnit.LB, "chicken")
    }

    @Test
    fun theFractionSlashIsASlash() {
        check("1⁄2 cup sugar", 0.5, MeasureUnit.CUP, "sugar")
        check("1 1⁄4 cups oats", 1.25, MeasureUnit.CUP, "oats")
    }

    @Test
    fun commasInNumbers() {
        check("1,000 g potatoes", 1000.0, MeasureUnit.G, "potatoes")
        check("1,5 l water", 1.5, MeasureUnit.L, "water")
        check("0,25 l cream", 0.25, MeasureUnit.L, "cream")
        check("2 onions, chopped", 2.0, MeasureUnit.ITEM, "onions")
    }

    @Test
    fun shortUnits() {
        check("2 T olive oil", 2.0, MeasureUnit.TBSP, "olive oil")
        check("2 t vanilla", 2.0, MeasureUnit.TSP, "vanilla")
        check("3 Tbsps. butter", 3.0, MeasureUnit.TBSP, "butter")
        check("2 tsps cumin", 2.0, MeasureUnit.TSP, "cumin")
        check("1 c. rice", 1.0, MeasureUnit.CUP, "rice")
    }

    @Test
    fun aCanWithItsSizeIsACan() {
        check("1 14.5 oz can diced tomatoes", 1.0, MeasureUnit.CAN, "diced tomatoes")
        check("2 15-ounce cans black beans, drained", 2.0, MeasureUnit.CAN, "black beans")
        check("1 (14.5 oz) can diced tomatoes", 1.0, MeasureUnit.CAN, "diced tomatoes")
        assertEquals("14.5 oz", IngredientLineParser.parse("1 14.5 oz can diced tomatoes").prep)
    }

    @Test
    fun aZeroDenominatorIsNotInfinity() {
        assertEquals(null, IngredientLineParser.parse("1/0 cup flour").quantity)
    }
}
