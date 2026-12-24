package com.rfp.service.catalog.docling

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** Rows and headers below are shaped like what docling-serve 1.43 returned for a real distributor catalog page. */
class TableCellLocatorTest {

    private val headers = listOf("HP", "Nameplate RPM", "Full Load Amps", "Motor Service Factor", "Ins. Class",
        "Shaft Dia. (in)", "Overall Length (in)", "Brand", "Mfr. Model", "Item No.")

    private fun table(vararg rows: List<String>, header: List<String> = headers, id: String = "t0") = ParsedTable(
        tableId = id, page = 17, rows = rows.size + 1, columns = header.size,
        cells = header.mapIndexed { c, text -> TableCell(0, c, text, isHeader = true) } +
            rows.flatMapIndexed { r, row ->
                row.mapIndexed { c, text ->
                    TableCell(r + 1, c, text, isHeader = false, bbox = listOf(c * 40.0, 600.0 - r * 10, c * 40.0 + 38, 608.0 - r * 10))
                }
            },
    )

    private val plain = table(
        listOf("1 /6", "1,725", "4.2 A", "1.35", "B", "1 /2", "9 5 /16", "Dayton", "6XH64", "6XH64"),
        listOf("1 /4", "1,140", "4.5 A", "1", "B", "1 /2", "10 5 /16", "U.S. Motors", "D16B3N4Z9", "617L20"),
    )

    private fun column(tables: TableCellLocator, item: String, attribute: String, value: Any): Int? =
        tables.rowOf(item)?.let { tables.cellOf(it, attribute, value) }?.cell?.column

    @Test
    fun `finds a value in its product's own row`() {
        val locator = TableCellLocator(listOf(plain))
        val row = locator.rowOf("617L20")!!
        assertThat(row.identity.row).isEqualTo(2)

        val anchor = locator.cellOf(row, "nameplate_rpm", 1140.0)!!
        assertThat(anchor.cell.text).isEqualTo("1,140")
        val json = ObjectMapper().readTree(anchor.toJson())
        assertThat(json["page"].asInt()).isEqualTo(17)
        assertThat(json["row"].asInt()).isEqualTo(2)
        assertThat(json["bbox"]).hasSize(4)
        // contracts/tender-line.schema.json closes the anchor to additional properties.
        assertThat(json.fieldNames().asSequence().toSet()).containsExactlyInAnyOrder("page", "table_id", "row", "bbox")
    }

    @Test
    fun `reads fractions as the text layer spaces them and as they are stored`() {
        val locator = TableCellLocator(listOf(plain))
        assertThat(column(locator, "617L20", "overall_length_in", 10.3125)).isEqualTo(6)
        assertThat(column(locator, "6XH64", "power_hp", 0.167)).isEqualTo(0)
        assertThat(column(locator, "6XH64", "shaft_dia_in", 0.5)).isEqualTo(5)
    }

    @Test
    fun `a rounded match is accepted for a fraction only`() {
        val locator = TableCellLocator(listOf(plain))
        assertThat(column(locator, "617L20", "nameplate_rpm", 1141.0)).isNull()
    }

    @Test
    fun `the header decides between two cells holding the same number`() {
        val row = listOf("1", "1,725", "1", "1", "B", "1", "12", "Dayton", "5K917", "5K917")
        val locator = TableCellLocator(listOf(table(row)))
        assertThat(column(locator, "5K917", "service_factor", 1)).isEqualTo(3)
        assertThat(column(locator, "5K917", "shaft_dia_in", 1.0)).isEqualTo(5)
    }

    @Test
    fun `a value no header supports is not anchored to a lookalike`() {
        val locator = TableCellLocator(listOf(plain))
        // "phase: 1" comes from the section heading; the 1 in this row is the service factor.
        assertThat(column(locator, "617L20", "phase", 1)).isNull()
        assertThat(column(locator, "617L20", "waterproof", true)).isNull()
    }

    @Test
    fun `a fused row still yields the cell that encloses the value`() {
        val fused = table(listOf("1 /4", "1,725 1,725", "5.7 A 5.1 A", "1 1.35", "B B", "1 /2 1 /2", "9 1 /16 8 7 /16",
            "Leeson U.S. Motors", "048S17D2042 D14B2N49", "19YW03 56JC15"))
        val locator = TableCellLocator(listOf(fused))
        assertThat(column(locator, "56JC15", "full_load_amps_a", "5.1")).isEqualTo(2)
        assertThat(column(locator, "19YW03", "brand", "Leeson")).isEqualTo(7)
    }

    @Test
    fun `an item number quoted as an accessory does not claim that row`() {
        val header = listOf("Capacitor Req.", "Overall Length (in)", "Item No.")
        val locator = TableCellLocator(listOf(table(
            listOf("2MDV4", "10", "5K100"), listOf("None", "12", "2MDV4"), header = header)))
        assertThat(locator.rowOf("2MDV4")!!.identity.row).isEqualTo(2)
    }

    @Test
    fun `an item number listed in two rows is ambiguous, so it has no row`() {
        val locator = TableCellLocator(listOf(plain, plain.copy(tableId = "t1")))
        assertThat(locator.rowOf("617L20")).isNull()
    }

    @Test
    fun `with repeated column groups the product's own group is used`() {
        val header = listOf("MFD", "Dia. (in)", "Item No.", "Dia. (in)", "Item No.")
        val locator = TableCellLocator(listOf(table(listOf("5", "2", "AAA11", "2", "BBB22"), header = header)))
        assertThat(column(locator, "BBB22", "dia_in", 2)).isEqualTo(3)
        assertThat(column(locator, "AAA11", "dia_in", 2)).isEqualTo(1)
        assertThat(column(locator, "BBB22", "mfd", 5)).isEqualTo(0)
    }

    @Test
    fun `letters printed against a number are only ignored when they are a unit`() {
        val header = listOf("Frame", "Voltage", "Item No.")
        val locator = TableCellLocator(listOf(table(listOf("48Z", "115V", "5K100"), header = header)))
        assertThat(column(locator, "5K100", "frame", "48")).isNull()
        assertThat(column(locator, "5K100", "frame", "48Z")).isEqualTo(0)
        assertThat(column(locator, "5K100", "voltage_v", "115")).isEqualTo(1)
    }

    @Test
    fun `a multi-voltage value matches the cell that prints its unit`() {
        val locator = TableCellLocator(listOf(table(listOf("48Z", "115/208-230V", "5K100"), header = listOf("Frame", "Voltage (AC)", "Item No."))))
        assertThat(column(locator, "5K100", "voltage_v", "115/208-230")).isEqualTo(1)
        assertThat(column(locator, "5K100", "voltage_v", "115/208")).isNull()
    }
}
