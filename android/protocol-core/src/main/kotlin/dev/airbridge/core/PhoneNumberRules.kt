package dev.airbridge.core

object PhoneNumberRules {
    const val MAX_BYTES: Int = 32

    fun isDialable(number: String): Boolean {
        if (number.toByteArray(Charsets.UTF_8).size !in 1..MAX_BYTES) return false
        var index = 0
        if (number[0] == '+') {
            if (number.length < 2 || number[1] !in '0'..'9') return false
            index = 1
        } else if (number[0] !in '0'..'9') {
            return false
        }
        while (index < number.length) {
            val char = number[index]
            if (char !in '0'..'9' && char != ',' && char != ';') return false
            index += 1
        }
        return true
    }
}
