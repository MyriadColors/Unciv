package com.unciv.models.stats

import com.unciv.logic.civilization.NotificationIcons
import com.unciv.utils.EnumLookup

enum class SubStat(val text: String, val icon: String) : GameResource {
    GoldenAgePoints("Golden Age points", NotificationIcons.Happiness),
    StoredFood("Stored Food", NotificationIcons.Food), // city-scoped
    ;
    companion object : EnumLookup<SubStat>(entries, { it.text })
}
