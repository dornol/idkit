package io.github.dornol.idkit.redis

import io.github.dornol.idkit.worker.FencedOperationResult
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.sync.RedisCommands

/**
 * Executes a Redis Lua side effect only when its fencing token is newer, atomically.
 *
 * ### Writing `operationScript`
 *  - `KEYS[1]` and `ARGV[1]` are reserved for the fencing key and token. Your
 *    [execute] `operationKeys` are therefore available as `KEYS[2]`, `KEYS[3]`, … and your
 *    `operationArgs` as `ARGV[2]`, `ARGV[3]`, ….
 *  - The script body runs inside a Lua function. Returning `false` or `0` aborts: the fencing
 *    token is **not** advanced and [execute] returns [FencedOperationResult.REJECTED_STALE]
 *    (the same as earlier versions, where `return 0` ended the script before the token write).
 *    Any other return value, or no return at all, counts as applied and advances the token.
 *  - If the script raises an error, the token is not advanced. Note that Redis does not roll
 *    back writes the script already performed before the error.
 */
class RedisFencedScriptExecutor(
    private val commands: RedisCommands<String, String>,
    private val keyPrefix: String = "idkit:fencing",
) {
    fun execute(
        resource: String,
        fencingToken: Long,
        operationScript: String,
        operationKeys: Array<String> = emptyArray(),
        operationArgs: Array<String> = emptyArray(),
    ): FencedOperationResult {
        require(resource.isNotBlank()) { "resource must not be blank" }
        require(fencingToken > 0) { "fencingToken must be > 0" }
        require(operationScript.isNotBlank()) { "operationScript must not be blank" }
        // Newlines around the body keep a trailing `--` comment in the user script from
        // swallowing the wrapper's `end`.
        val script = FENCING_TOKEN_LUA_PRELUDE +
                "local current = redis.call('get', KEYS[1]); " +
                "if current and not idkit_is_newer(ARGV[1], current) then return 0 end; " +
                "local function idkit_operation()\n" + operationScript + "\nend; " +
                "local idkit_result = idkit_operation(); " +
                "if idkit_result == false or idkit_result == 0 then return 0 end; " +
                "redis.call('set', KEYS[1], ARGV[1]); return 1"
        val result = commands.eval<Long>(
            script,
            ScriptOutputType.INTEGER,
            arrayOf(key(resource), *operationKeys),
            fencingToken.toString(),
            *operationArgs,
        )
        return if (result == 0L) FencedOperationResult.REJECTED_STALE else FencedOperationResult.APPLIED
    }

    private fun key(resource: String) = "$keyPrefix:$resource"
}
