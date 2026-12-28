// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Both languages must offer every text with the same placeholders, so no screen falls back to the other language. */
class StringResourcesTest {
    private fun texts(dir: String): Map<String, List<String>> {
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/$dir/strings.xml")).documentElement
        val children = root.childNodes
        return buildMap {
            for (i in 0 until children.length) {
                val e = children.item(i) as? Element ?: continue
                if (e.getAttribute("translatable") == "false") continue
                val name = e.getAttribute("name")
                when (e.tagName) {
                    "string" -> put(name, listOf(e.textContent))
                    "plurals" -> {
                        val items = e.getElementsByTagName("item")
                        for (j in 0 until items.length) {
                            val item = items.item(j) as Element
                            put("$name[${item.getAttribute("quantity")}]", listOf(item.textContent))
                        }
                    }
                    "string-array" -> put(name, (0 until e.getElementsByTagName("item").length).map { e.getElementsByTagName("item").item(it).textContent })
                }
            }
        }
    }

    private fun placeholders(text: String) = PLACEHOLDER.findAll(text).map { it.value }.sorted().toList()

    @Test
    fun `Dutch and English have the same texts with the same placeholders`() {
        val dutch = texts("values")
        val english = texts("values-en")
        assertEquals(dutch.keys, english.keys)
        dutch.forEach { (key, values) ->
            assertEquals(key, values.map(::placeholders), english.getValue(key).map(::placeholders))
            assertTrue(key, english.getValue(key).all { it.isNotBlank() })
        }
    }

    private companion object {
        val PLACEHOLDER = Regex("""%(\d+\$)?[-#+ 0,(]*\d*(\.\d+)?[sdfxXc]""")
    }
}
