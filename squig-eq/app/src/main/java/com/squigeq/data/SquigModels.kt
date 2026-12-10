package com.squigeq.data

import com.squigeq.model.Curve

const val FLAT_TARGET = "Flat (0 dB)"

data class PhoneEntry(
    val brand: String,
    val name: String,
    val fileBase: String,
) {
    val fullName: String
        get() = if (brand.isBlank() || name.startsWith(brand, ignoreCase = true)) name else "$brand $name"
}

data class BrandGroup(val brand: String, val phones: List<PhoneEntry>)

data class PhoneBook(val groups: List<BrandGroup>, val cached: Boolean) {
    val count: Int get() = groups.sumOf { it.phones.size }
}

data class TargetList(val names: List<String>, val cached: Boolean)

data class Measurement(
    val left: Curve?,
    val right: Curve?,
    val averaged: Curve,
    val cached: Boolean,
)
