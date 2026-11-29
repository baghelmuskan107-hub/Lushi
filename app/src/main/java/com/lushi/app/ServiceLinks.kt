package com.lushi.app

import android.net.Uri
import java.util.Locale

object ServiceLinks {

    class Service(
        val id: String,
        val label: String,
        val aliases: List<String>,
        val searchUrl: (String) -> String
    )

    val all = listOf(
        Service(
            "amazon",
            "Amazon",
            listOf("amazon", "अमेज़न", "अमेजन")
        ) { q -> "https://www.amazon.in/s?k=" + Uri.encode(q) },
        Service(
            "flipkart",
            "Flipkart",
            listOf("flipkart", "फ्लिपकार्ट")
        ) { q -> "https://www.flipkart.com/search?q=" + Uri.encode(q) },
        Service(
            "myntra",
            "Myntra",
            listOf("myntra", "मिंत्रा")
        ) { q -> "https://www.myntra.com/" + slug(q) },
        Service(
            "meesho",
            "Meesho",
            listOf("meesho", "मीशो")
        ) { q -> "https://www.meesho.com/search?q=" + Uri.encode(q) },
        Service(
            "ajio",
            "AJIO",
            listOf("ajio", "एजियो")
        ) { q -> "https://www.ajio.com/search/?text=" + Uri.encode(q) },
        Service(
            "swiggy",
            "Swiggy",
            listOf("swiggy", "स्विगी")
        ) { q -> "https://www.swiggy.com/search?query=" + Uri.encode(q) },
        Service(
            "zomato",
            "Zomato",
            listOf("zomato", "ज़ोमैटो", "जोमैटो")
        ) { q -> "https://www.zomato.com/search?q=" + Uri.encode(q) },
        Service(
            "blinkit",
            "Blinkit",
            listOf("blinkit", "ब्लिंकिट")
        ) { q -> "https://blinkit.com/s/?q=" + Uri.encode(q) },
        Service(
            "zepto",
            "Zepto",
            listOf("zepto", "ज़ेप्टो", "जेप्टो")
        ) { q -> "https://www.zeptonow.com/search?query=" + Uri.encode(q) },
        Service(
            "bigbasket",
            "BigBasket",
            listOf("bigbasket", "big basket", "बिग बास्केट")
        ) { q -> "https://www.bigbasket.com/ps/?q=" + Uri.encode(q) },
        Service(
            "bookmyshow",
            "BookMyShow",
            listOf("bookmyshow", "book my show", "बुकमाईशो", "बुक माय शो")
        ) { q -> "https://in.bookmyshow.com/search?q=" + Uri.encode(q) },
        Service(
            "redbus",
            "RedBus",
            listOf("redbus", "red bus", "रेडबस", "रेड बस")
        ) { q ->
            val route = parseRoute(q)
            if (route != null) {
                "https://www.redbus.in/bus-tickets/" +
                    slug(route.first) + "-to-" + slug(route.second)
            } else {
                "https://www.redbus.in/"
            }
        },
        Service(
            "irctc",
            "IRCTC",
            listOf("irctc", "आईआरसीटीसी")
        ) { _ -> "https://www.irctc.co.in/nget/train-search" },
        Service(
            "naukri",
            "Naukri",
            listOf("naukri")
        ) { q -> "https://www.naukri.com/" + slug(q) + "-jobs" },
        Service(
            "linkedin",
            "LinkedIn",
            listOf("linkedin", "linked in", "लिंक्डइन")
        ) { q -> "https://www.linkedin.com/jobs/search/?keywords=" + Uri.encode(q) },
        Service(
            "indeed",
            "Indeed",
            listOf("indeed", "इंडीड")
        ) { q -> "https://in.indeed.com/jobs?q=" + Uri.encode(q) }
    )

    fun find(text: String): Service? =
        all.firstOrNull { service -> service.aliases.any { text.contains(it) } }

    fun query(text: String, service: Service): String {
        var value = text
        for (alias in service.aliases.sortedByDescending { it.length }) {
            value = value.replace(alias, " ")
        }
        return value.split(' ').filter { it.isNotBlank() && it !in noise }
            .joinToString(" ").trim()
    }

    fun parseRoute(query: String): Pair<String, String>? {
        val patterns = listOf(
            Regex("(?i)^(.+?)\\s+(?:se|to)\\s+(.+)$"),
            Regex("(?i)^(.+?)\\s+(?:से|तक)\\s+(.+)$")
        )
        for (pattern in patterns) {
            val match = pattern.find(query) ?: continue
            val from = match.groupValues[1].trim()
            val to = match.groupValues[2].trim()
            if (from.isNotBlank() && to.isNotBlank()) return from to to
        }
        val parts = query.split(' ').filter { it.isNotBlank() }
        if (parts.size >= 2) return parts[0] to parts[1]
        return null
    }

    private fun slug(value: String): String =
        value.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]+"), "-")
            .trim('-')

    private val noise = setOf(
        "pe", "par", "on", "me", "se", "ka", "ki", "ke", "ko", "tak",
        "search", "dhundo", "dhoondo", "khojo", "dhundh", "ढूंढो", "ढूँढो", "खोजो",
        "karo", "kar", "kardo", "do", "de", "dena", "dijiye",
        "order", "mangao", "manga", "mangwana", "book", "booking",
        "buy", "kharido", "kharidna", "purchase", "shopping",
        "jobs", "job", "vacancy", "hiring",
        "tickets", "ticket", "bus", "train", "movie", "movies", "show",
        "open", "launch", "start", "run", "shuru", "kholo", "khol", "kholiye",
        "kholna", "chalao", "chala", "chalu", "chalaen", "chalo", "jao", "jaao",
        "jaiye", "jana", "app", "application",
        "batao", "bata", "dikhao", "dikha", "chahiye", "chahiya", "chaiye",
        "please", "pls", "zara", "mujhe", "muje", "mera", "meri", "ek",
        "from", "to", "liye",
        "करो", "कर", "दो", "दीजिए", "कृपया", "मुझे", "एक", "को", "से", "का", "की", "के",
        "सर्च", "ढूंढो", "ढूँढो", "खोजो", "ऑर्डर", "बुक", "टिकट", "बस", "ट्रेन", "फिल्म",
        "खोलो", "खोल", "खोलिए", "चलाओ", "चला", "चालू", "शुरू", "ओपन", "जाओ", "जाएं",
        "बताओ", "बता", "दिखाओ", "दिखा", "चाहिए"
    )
}
