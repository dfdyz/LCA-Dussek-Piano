// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "LuaSupport.h"

#if HAS_LUA
// Only apply to Surge's outer calls. Lua's own protected calls share this budget.
static int callWithBudget(int instructions, lua_State *state, int args, int results, int handler)
{
    lua_sethook(
        state, [](lua_State *vm, lua_Debug *) { luaL_error(vm, "Lua instruction limit exceeded"); },
        LUA_MASKCOUNT, instructions);
    const auto status = lua_pcall(state, args, results, handler);
    lua_sethook(state, nullptr, 0, 0);
    return status;
}
#endif
