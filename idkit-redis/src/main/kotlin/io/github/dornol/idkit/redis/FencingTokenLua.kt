package io.github.dornol.idkit.redis

/**
 * Lua prelude defining `idkit_is_newer(candidate, current)` for fencing tokens.
 *
 * Tokens are positive `Long`s stored as canonical decimal strings (no sign, no leading zeros), so
 * comparing length first and then lexicographically is an exact numeric comparison over the full
 * 64-bit range. `tonumber` is not used: Redis Lua numbers are doubles, which cannot distinguish
 * tokens above 2^53 (e.g. 9007199254740993 and 9007199254740992 compare equal).
 *
 * A stored value that is not a canonical positive integer raises a script error instead of being
 * compared, so a corrupted key fails loudly rather than accepting or rejecting arbitrarily.
 */
internal const val FENCING_TOKEN_LUA_PRELUDE: String =
    "local function idkit_is_newer(candidate, current) " +
        "if not string.match(current, '^[1-9]%d*$') then " +
        "return error('idkit: stored fencing token is not a positive integer: ' .. current) end; " +
        "if #candidate ~= #current then return #candidate > #current end; " +
        "return candidate > current end; "
