package dev.novafile.nova

/**
 * Malformed NOVA input. Text errors carry a 1-based [line] and [column]; binary errors carry the byte [offset].
 * Positions are 0 when unknown.
 */
class NovaException @JvmOverloads constructor(
    val reason: String,
    val line: Int = 0,
    val column: Int = 0,
    val offset: Int = 0,
) : RuntimeException(if (line > 0) "$line:$column: $reason" else if (offset > 0) "offset $offset: $reason" else reason)
