package me.rerere.rikkahub.ui.components.rikkaui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RikkaUiNumberRangeTest {
    @Test
    fun `range normalization keeps finite ordered bounds for every input`() {
        val normal = RikkaNumberRange.of(0.0, 100.0, 1.0)
        assertEquals(0.0, normal.min, 0.0)
        assertEquals(100.0, normal.max, 0.0)
        assertEquals(0f, normal.fraction(-10.0), 0f)
        assertEquals(1f, normal.fraction(120.0), 0f)
        assertEquals(0.5f, normal.fraction(50.0), 1e-6f)
        assertEquals(25.0, normal.valueAt(0.25f), 1e-9)

        val reversed = RikkaNumberRange.of(10.0, 5.0, 1.0)
        assertEquals(10.0, reversed.min, 0.0)
        assertEquals(11.0, reversed.max, 0.0)

        val point = RikkaNumberRange.of(5.0, 5.0, 1.0)
        assertTrue(point.isPoint)
        assertEquals(5.0, point.clamp(-100.0), 0.0)
        assertEquals(5.0, point.valueAt(0.5f), 0.0)
        assertEquals(0f, point.fraction(5.0), 0f)
        assertFalse(point.fraction(5.0).isNaN())

        val nonFinite = RikkaNumberRange.of(Double.NaN, Double.NaN, 1.0)
        assertTrue(nonFinite.min.isFinite() && nonFinite.max.isFinite() && nonFinite.min <= nonFinite.max)

        val foldedSpan = RikkaNumberRange.of(1e308, -1e308, 100.0)
        assertTrue(foldedSpan.min.isFinite() && foldedSpan.max.isFinite() && foldedSpan.min <= foldedSpan.max)
        assertTrue(foldedSpan.max >= foldedSpan.min)
        assertTrue(foldedSpan.fraction(1e308).isFinite())

        val maxMin = RikkaNumberRange.of(Double.MAX_VALUE, -1e308, 1.0)
        assertEquals(Double.MAX_VALUE, maxMin.min, 0.0)
        assertEquals(Double.MAX_VALUE, maxMin.max, 0.0)
        assertTrue(maxMin.clamp(Double.POSITIVE_INFINITY).isFinite())
        assertTrue(maxMin.valueAt(0.5f).isFinite())
    }

    @Test
    fun `range clamp fraction and valueAt never throw or leak NaN`() {
        val range = RikkaNumberRange.of(-1e308, 1e308, 1.0)
        assertEquals(-1e308, range.clamp(Double.NEGATIVE_INFINITY), 0.0)
        assertEquals(1e308, range.clamp(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(range.min, range.clamp(Double.NaN), 0.0)
        assertEquals(range.min, range.clamp(-2e308), 0.0)
        assertEquals(range.max, range.clamp(2e308), 0.0)

        val mid = range.fraction(0.0)
        assertTrue(mid.isFinite())
        assertEquals(0.5f, mid, 1e-6f)
        assertEquals(0f, range.fraction(Double.NEGATIVE_INFINITY), 0f)
        assertEquals(1f, range.fraction(Double.POSITIVE_INFINITY), 0f)
        assertEquals(0f, range.fraction(Double.NaN), 0f)

        listOf(-2f, -0.5f, 0f, 0.5f, 1f, 2f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY).forEach { f ->
            val v = range.valueAt(f)
            assertTrue("valueAt($f) must be finite", v.isFinite())
            assertTrue(v >= range.min && v <= range.max)
        }
    }

    @Test
    fun `stepper normalizes reversed and default-conflicting ranges without throwing`() {
        // <Stepper value={1} min={10} max={5} />
        val reversed = resolveRikkaStepperModel(mapOf("value" to 1, "min" to 10, "max" to 5))
        assertEquals(10.0, reversed.range.min, 0.0)
        assertEquals(11.0, reversed.range.max, 0.0)
        assertEquals(10.0, reversed.current, 0.0)
        assertTrue(reversed.canIncrease)
        assertFalse(reversed.canDecrease)
        val increased = reversed.resolveWrite(reversed.current + reversed.step)
        assertNotNull(increased)
        assertTrue(increased!!.isFinite() && increased in reversed.range.min..reversed.range.max)
        assertNull(reversed.resolveWrite(Double.NaN))

        // <Stepper value={150} min={100} /> (default max=99 conflicts with min)
        val defaultMax = resolveRikkaStepperModel(mapOf("value" to 150, "min" to 100))
        assertEquals(100.0, defaultMax.range.min, 0.0)
        assertEquals(101.0, defaultMax.range.max, 0.0)
        assertEquals(101.0, defaultMax.current, 0.0)
        assertTrue(defaultMax.canDecrease)
        assertFalse(defaultMax.canIncrease)
        val decreased = defaultMax.resolveWrite(defaultMax.current - defaultMax.step)
        assertEquals(100.0, decreased!!, 0.0)

        // Missing value with min above default max
        val missingValue = resolveRikkaStepperModel(mapOf("min" to 100))
        assertEquals(100.0, missingValue.current, 0.0)
        assertTrue(missingValue.canIncrease)
        val next = missingValue.resolveWrite(missingValue.current + missingValue.step)!!
        assertTrue(next.isFinite() && next in missingValue.range.min..missingValue.range.max)

        // Value in the empty interval and negative reversed range
        val gapValue = resolveRikkaStepperModel(mapOf("value" to 7, "min" to 10, "max" to 5))
        assertEquals(10.0, gapValue.current, 0.0)
        assertTrue(gapValue.canIncrease)
        assertFalse(gapValue.canDecrease)

        val negative = resolveRikkaStepperModel(mapOf("value" to -10, "min" to 0, "max" to -5))
        assertEquals(0.0, negative.range.min, 0.0)
        assertEquals(1.0, negative.range.max, 0.0)
        assertEquals(0.0, negative.current, 0.0)
        assertTrue(negative.canIncrease)
        assertFalse(negative.canDecrease)
    }

    @Test
    fun `stepper handles non-finite props invalid steps and out-of-range values`() {
        val nanValue = resolveRikkaStepperModel(mapOf("value" to Double.NaN, "min" to 100, "max" to 0))
        assertEquals(100.0, nanValue.current, 0.0)
        assertTrue(nanValue.range.min <= nanValue.range.max)
        val infValue = resolveRikkaStepperModel(mapOf("value" to Double.POSITIVE_INFINITY, "min" to 0, "max" to 100))
        assertEquals(0.0, infValue.current, 0.0)
        assertTrue(infValue.resolveWrite(Double.POSITIVE_INFINITY)!!.isFinite())

        listOf(0, -1, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, "abc").forEach { rawStep ->
            val model = resolveRikkaStepperModel(mapOf("value" to 1, "min" to 0, "max" to 10, "step" to rawStep))
            assertEquals(1.0, model.step, 0.0)
            assertTrue(model.canIncrease)
            assertTrue(model.canDecrease)
        }

        val above = resolveRikkaStepperModel(mapOf("value" to 150, "min" to 0, "max" to 100))
        assertEquals(100.0, above.current, 0.0)
        assertTrue(above.canDecrease)
        assertFalse(above.canIncrease)

        val below = resolveRikkaStepperModel(mapOf("value" to -5, "min" to 0, "max" to 100))
        assertEquals(0.0, below.current, 0.0)
        assertFalse(below.canDecrease)
        assertTrue(below.canIncrease)
    }

    @Test
    fun `stepper writes stay finite and within bounds after rounding`() {
        val decimalMax = resolveRikkaStepperModel(mapOf("value" to 10, "min" to 0, "max" to 10.5, "step" to 1))
        assertTrue(decimalMax.canIncrease)
        val written = decimalMax.resolveWrite(11.0)!!
        assertTrue(written.isFinite())
        assertTrue(written <= 10.5)
        assertEquals(10.5, written, 0.0)

        val settled = resolveRikkaStepperModel(mapOf("value" to 10.5, "min" to 0, "max" to 10.5, "step" to 1))
        assertFalse(settled.canIncrease)

        val fractionalMax = resolveRikkaStepperModel(mapOf("value" to 0.99, "min" to 0, "max" to 0.9999, "step" to 0.1))
        val rounded = fractionalMax.resolveWrite(1.5)!!
        assertTrue(rounded.isFinite())
        assertTrue(rounded <= 0.9999)

        val tinyStep = resolveRikkaStepperModel(mapOf("value" to 1e12, "min" to 0, "max" to 2e12, "step" to 0.000001))
        assertFalse(tinyStep.canIncrease)
        assertFalse(tinyStep.canDecrease)

        val huge = resolveRikkaStepperModel(
            mapOf("value" to Double.MAX_VALUE, "min" to Double.MAX_VALUE, "max" to Double.MAX_VALUE, "step" to 1),
        )
        assertEquals(Double.MAX_VALUE, huge.current, 0.0)
        assertFalse(huge.canIncrease)
        assertFalse(huge.canDecrease)
        assertTrue(huge.resolveWrite(Double.POSITIVE_INFINITY)!!.isFinite())
    }

    @Test
    fun `slider and gauge share normalized bounds and never produce NaN fractions`() {
        val slider = resolveRikkaSliderModel(mapOf("value" to 1, "min" to 10, "max" to 5))
        assertEquals(10.0, slider.range.min, 0.0)
        assertEquals(11.0, slider.range.max, 0.0)
        assertEquals(10.0, slider.current, 0.0)
        assertEquals(0f, slider.fraction, 0f)
        val committed = slider.resolveWrite(10.4)!!
        assertTrue(committed in slider.range.min..slider.range.max)
        assertNull(slider.resolveWrite(Double.POSITIVE_INFINITY))

        val extremeSlider = resolveRikkaSliderModel(
            mapOf("value" to 0, "min" to -1e308, "max" to 1e308, "step" to 1),
        )
        assertEquals(0.5f, extremeSlider.fraction, 1e-6f)
        assertEquals(0, extremeSlider.steps)
        assertTrue(extremeSlider.resolveWrite(0.0)!!.isFinite())

        val foldedSlider = resolveRikkaSliderModel(
            mapOf("value" to 1, "min" to 1e308, "max" to -1e308, "step" to 0),
        )
        assertTrue(foldedSlider.range.min.isFinite() && foldedSlider.range.max.isFinite())
        assertTrue(foldedSlider.range.min <= foldedSlider.range.max)
        assertFalse(foldedSlider.fraction.isNaN())
        assertEquals(1.0, foldedSlider.step, 0.0)
        val rounded = resolveRikkaSliderModel(
            mapOf("value" to 0.99, "min" to 0, "max" to 0.9999, "step" to 0.1),
        ).resolveWrite(0.9999)!!
        assertTrue(rounded.isFinite() && rounded <= 0.9999)

        val sliderNan = resolveRikkaSliderModel(mapOf("value" to Double.NaN, "min" to 0, "max" to 100, "step" to -1))
        assertEquals(0.0, sliderNan.current, 0.0)
        assertEquals(1.0, sliderNan.step, 0.0)
        assertEquals(99, sliderNan.steps)

        val gauge = resolveRikkaGaugeModel(mapOf("value" to 50, "min" to 10, "max" to 5))
        assertEquals(10.0, gauge.range.min, 0.0)
        assertEquals(110.0, gauge.range.max, 0.0)
        assertEquals(0.4f, gauge.fraction, 1e-6f)
        assertEquals(10.0, gauge.range.clamp(-50.0), 0.0)
        assertEquals(110.0, gauge.range.clamp(500.0), 0.0)

        val gaugeDefaultMax = resolveRikkaGaugeModel(mapOf("value" to 20, "min" to 10))
        assertEquals(10.0, gaugeDefaultMax.range.min, 0.0)
        assertEquals(100.0, gaugeDefaultMax.range.max, 0.0)
        assertTrue(gaugeDefaultMax.fraction.isFinite())

        val gaugePoint = resolveRikkaGaugeModel(mapOf("value" to 10, "min" to 10, "max" to 10))
        assertEquals(0f, gaugePoint.fraction, 0f)
        assertEquals(10.0, gaugePoint.range.valueAt(0.5f), 0.0)

        val gaugeFinite = resolveRikkaGaugeModel(
            mapOf("value" to Double.POSITIVE_INFINITY, "min" to 1e308, "max" to -1e308),
        )
        assertTrue(gaugeFinite.range.min.isFinite() && gaugeFinite.range.max.isFinite())
        assertTrue(gaugeFinite.fraction.isFinite())
    }

    @Test
    fun `persisted out-of-range state is clamped by the shared stepper model`() {
        val surface = RikkaUiSurface()
        surface.update(
            RikkaUiParser.parse(
                """<state v={1} persist="range"/><Stepper bind:value={v} min={0} max={100} />""",
            ),
        )
        val key = surface.persistKeys.single()
        surface.restorePersisted(key, mapOf("v" to 150.0))
        val model = resolveRikkaStepperModel(mapOf("value" to surface.get("v"), "min" to 0, "max" to 100))
        assertEquals(100.0, model.current, 0.0)
        assertTrue(model.canDecrease)
        assertFalse(model.canIncrease)
        val next = model.resolveWrite(model.current - model.step)!!
        assertEquals(99.0, next, 0.0)
    }

    @Test
    fun `checker reports static range step and value issues while skipping dynamic bounds`() {
        val reversedStepper = RikkaUiChecker.check("""<Stepper value={1} min={10} max={5} />""")
        assertFalse(reversedStepper.ok)
        assertTrue(reversedStepper.issues.any { it.code == "invalid-range" && it.severity == DiagnosticSeverity.ERROR })
        assertTrue("invalid-range" in RikkaUiChecker.REPAIR_FATAL_CODES)

        val defaultMaxStepper = RikkaUiChecker.check("""<Stepper value={150} min={100} />""")
        assertFalse(defaultMaxStepper.ok)
        assertTrue(defaultMaxStepper.issues.any { it.code == "invalid-range" })

        val reversedSlider = RikkaUiChecker.check("""<Slider value={5} min={10} max={5} />""")
        assertFalse(reversedSlider.ok)
        assertTrue(reversedSlider.issues.any { it.code == "invalid-range" })

        val reversedGauge = RikkaUiChecker.check("""<Gauge value={5} min={200} />""")
        assertFalse(reversedGauge.ok)
        assertTrue(reversedGauge.issues.any { it.code == "invalid-range" })

        val valid = RikkaUiChecker.check("""<Stepper value={1} min={0} max={10} />""")
        assertTrue("Expected valid stepper, got: ${valid.issues}", valid.ok)
        assertTrue(valid.issues.none { it.code in setOf("invalid-range", "invalid-step", "value-out-of-range") })

        val dynamic = RikkaUiChecker.check(
            """<state lo={10} hi={5} v={1}/><Stepper value={v} min={lo} max={hi} />""",
        )
        assertTrue("Dynamic bounds must not be statically rejected: ${dynamic.issues}", dynamic.ok)
        assertTrue(dynamic.issues.none { it.code == "invalid-range" })

        val negativeQuoted = RikkaUiChecker.check("""<Stepper value={-5} min="-10" max="-5" />""")
        assertTrue("Quoted negative bounds should be valid, got: ${negativeQuoted.issues}", negativeQuoted.ok)
        assertTrue(negativeQuoted.issues.none { it.code == "invalid-range" || it.code == "value-out-of-range" })

        val defaultMinNegativeValue = RikkaUiChecker.check("""<Stepper value={-5} />""")
        assertTrue("Expected negative value to inherit min=-5, got: ${defaultMinNegativeValue.issues}", defaultMinNegativeValue.ok)
        assertTrue(defaultMinNegativeValue.issues.none { it.code == "value-out-of-range" })

        val invalidSteps = listOf(
            """<Stepper value={1} min={0} max={10} step={0} />""",
            """<Slider value={5} min={0} max={10} step={-1} />""",
            """<Stepper value={1} min={0} max={10} step="NaN" />""",
        )
        invalidSteps.forEach { source ->
            val res = RikkaUiChecker.check(source)
            assertTrue("invalid-step is a warning and should not fail check: ${res.issues}", res.ok)
            assertTrue(res.issues.any { it.code == "invalid-step" && it.severity == DiagnosticSeverity.WARNING })
        }

        val outOfRange = RikkaUiChecker.check("""<Stepper value={150} min={0} max={100} />""")
        assertTrue(outOfRange.ok)
        assertTrue(outOfRange.issues.any { it.code == "value-out-of-range" && it.severity == DiagnosticSeverity.WARNING })
    }

    @Test
    fun `checker treats bind value as dynamic and matches component numeric defaults`() {
        val boundNegative = RikkaUiChecker.check(
            """<state v={-10}/><Stepper bind:value={v} max={-5} />""",
        )
        assertTrue("Bound negative value should inherit min=-10: ${boundNegative.issues}", boundNegative.ok)
        assertTrue(boundNegative.issues.none { it.code in setOf("invalid-range", "value-out-of-range") })

        val dynamicValueNegative = RikkaUiChecker.check(
            """<state v={-10}/><Stepper value={v} max={-5} />""",
        )
        assertTrue("Dynamic value should match bind:value handling: ${dynamicValueNegative.issues}", dynamicValueNegative.ok)
        assertTrue(dynamicValueNegative.issues.none { it.code in setOf("invalid-range", "value-out-of-range") })

        val boundReversed = RikkaUiChecker.check(
            """<state v={-10}/><Stepper bind:value={v} min={10} max={5} />""",
        )
        assertFalse(boundReversed.ok)
        assertTrue(boundReversed.issues.any { it.code == "invalid-range" && it.severity == DiagnosticSeverity.ERROR })

        val boundHighMin = RikkaUiChecker.check(
            """<state v={-10}/><Stepper bind:value={v} min={100} />""",
        )
        assertFalse(boundHighMin.ok)
        assertTrue(boundHighMin.issues.any { it.code == "invalid-range" })

        val boundSliderNegative = RikkaUiChecker.check(
            """<state v={-10}/><Slider bind:value={v} min={-20} max={-5} />""",
        )
        assertTrue("Bound negative slider range should be valid: ${boundSliderNegative.issues}", boundSliderNegative.ok)
        assertTrue(boundSliderNegative.issues.none { it.code in setOf("invalid-range", "value-out-of-range") })

        val boundGaugeNegative = RikkaUiChecker.check(
            """<state v={-10}/><Gauge bind:value={v} min={-20} max={-5} />""",
        )
        assertTrue("Bound negative gauge range should be valid: ${boundGaugeNegative.issues}", boundGaugeNegative.ok)
        assertTrue(boundGaugeNegative.issues.none { it.code in setOf("invalid-range", "value-out-of-range") })

        val gaugeDefaultMax = RikkaUiChecker.check("""<Gauge value={150} />""")
        assertTrue(gaugeDefaultMax.ok)
        assertTrue(gaugeDefaultMax.issues.any { it.code == "value-out-of-range" && it.severity == DiagnosticSeverity.WARNING })

        val gaugeDefaultMinConflict = RikkaUiChecker.check("""<Gauge value={-10} max={-5} />""")
        assertFalse(gaugeDefaultMinConflict.ok)
        assertTrue(gaugeDefaultMinConflict.issues.any { it.code == "invalid-range" })
    }

    @Test
    fun `checker resolves duplicate numeric attributes with last-write-wins semantics`() {
        val duplicateMinValid = RikkaUiChecker.check("""<Stepper value={1} min={10} min={0} max={5} />""")
        assertTrue("Last duplicate min should win: ${duplicateMinValid.issues}", duplicateMinValid.ok)
        assertTrue(duplicateMinValid.issues.none { it.code == "invalid-range" })

        val duplicateMinInvalid = RikkaUiChecker.check("""<Stepper value={1} min={0} min={10} max={5} />""")
        assertFalse(duplicateMinInvalid.ok)
        assertTrue(duplicateMinInvalid.issues.any { it.code == "invalid-range" })

        val duplicateMaxValid = RikkaUiChecker.check("""<Stepper value={1} min={0} max={-5} max={5} />""")
        assertTrue("Last duplicate max should win: ${duplicateMaxValid.issues}", duplicateMaxValid.ok)
        assertTrue(duplicateMaxValid.issues.none { it.code == "invalid-range" })

        val duplicateMaxInvalid = RikkaUiChecker.check("""<Stepper value={1} min={0} max={5} max={-5} />""")
        assertFalse(duplicateMaxInvalid.ok)
        assertTrue(duplicateMaxInvalid.issues.any { it.code == "invalid-range" })

        val duplicateValueLastValid = RikkaUiChecker.check("""<Stepper value={150} value={1} min={0} max={10} />""")
        assertTrue(duplicateValueLastValid.ok)
        assertTrue(duplicateValueLastValid.issues.none { it.code == "value-out-of-range" })

        val duplicateValueLastInvalid = RikkaUiChecker.check("""<Stepper value={1} value={150} min={0} max={10} />""")
        assertTrue(duplicateValueLastInvalid.ok)
        assertTrue(duplicateValueLastInvalid.issues.any { it.code == "value-out-of-range" && it.severity == DiagnosticSeverity.WARNING })

        val boundThenValue = RikkaUiChecker.check(
            """<state v={-10}/><Stepper bind:value={v} value={-10} max={-5} />""",
        )
        assertTrue("Later static value should override bind:value: ${boundThenValue.issues}", boundThenValue.ok)
        assertTrue(boundThenValue.issues.none { it.code in setOf("invalid-range", "value-out-of-range") })

        val valueThenBound = RikkaUiChecker.check(
            """<state v={-10}/><Stepper value={-10} bind:value={v} max={-5} />""",
        )
        assertTrue("Later bind:value should make value dynamic: ${valueThenBound.issues}", valueThenBound.ok)
        assertTrue(valueThenBound.issues.none { it.code in setOf("invalid-range", "value-out-of-range") })

        val bindMinLast = RikkaUiChecker.check(
            """<state m={0}/><Stepper value={1} min={10} bind:min={m} max={5} />""",
        )
        assertTrue("Later bind:min should supersede earlier min: ${bindMinLast.issues}", bindMinLast.ok)
        assertTrue(bindMinLast.issues.none { it.code == "invalid-range" })

        val plainMinLastInvalid = RikkaUiChecker.check(
            """<state m={0}/><Stepper value={1} bind:min={m} min={10} max={5} />""",
        )
        assertFalse(plainMinLastInvalid.ok)
        assertTrue(plainMinLastInvalid.issues.any { it.code == "invalid-range" })

        val duplicateStepValid = RikkaUiChecker.check("""<Stepper value={1} min={0} max={10} step={0} step={1} />""")
        assertTrue(duplicateStepValid.ok)
        assertTrue(duplicateStepValid.issues.none { it.code == "invalid-step" })

        val duplicateStepInvalid = RikkaUiChecker.check("""<Stepper value={1} min={0} max={10} step={1} step={0} />""")
        assertTrue(duplicateStepInvalid.ok)
        assertTrue(duplicateStepInvalid.issues.any { it.code == "invalid-step" && it.severity == DiagnosticSeverity.WARNING })
    }
}
