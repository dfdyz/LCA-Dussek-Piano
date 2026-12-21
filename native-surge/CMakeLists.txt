cmake_minimum_required(VERSION 3.22)
project(surge_jni VERSION 1.4.1 LANGUAGES C CXX)

find_package(JNI REQUIRED)
set(SURGE_SOURCE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../vendor/surge" CACHE PATH "Surge XT source tree")
get_filename_component(SURGE_SOURCE_DIR "${SURGE_SOURCE_DIR}" ABSOLUTE)
set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>")
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(ENABLE_LTO OFF CACHE BOOL "Link-time optimization")
set(SURGE_SKIP_JUCE_FOR_RACK ON)
set(SURGE_SKIP_ODDSOUND_MTS ON)
set(SURGE_LUA_IMPL puc CACHE STRING "Embedded Lua backend")
set(SURGE_COMPILE_BLOCK_SIZE 32)
foreach(component XT FX CLAP TESTRUNNER PYTHON_BINDINGS RS RS_EXAMPLES)
    set(SURGE_BUILD_${component} OFF)
endforeach()
add_subdirectory("${SURGE_SOURCE_DIR}" surge EXCLUDE_FROM_ALL)

# Surge resolves r8brain relative to the top-level project.
get_target_property(sources surge-common SOURCES)
list(REMOVE_ITEM sources "${CMAKE_SOURCE_DIR}/libs/r8brain-free-src/r8bbase.cpp")
list(APPEND sources "${SURGE_SOURCE_DIR}/libs/r8brain-free-src/r8bbase.cpp")
target_include_directories(surge-common PRIVATE "${SURGE_SOURCE_DIR}/libs/r8brain-free-src")

# SurgeSynthesizer accepts only a factory path. Isolate preferences before
# storage reads MIDI mappings, and skip the patch index for direct FXP loads.
set(storage_source "${SURGE_SOURCE_DIR}/src/common/SurgeStorage.cpp")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${storage_source}")
file(READ "${storage_source}" storage)
string(FIND "${storage}" "bool hasSuppliedDataPath =" start)
string(FIND "${storage}" "initializeUserDataPaths();" end)
if(start LESS 0 OR end LESS_EQUAL start)
    message(FATAL_ERROR "Unsupported SurgeStorage constructor. Check the Surge XT revision.")
endif()
string(SUBSTRING "${storage}" 0 ${start} prefix)
string(SUBSTRING "${storage}" ${end} -1 suffix)
string(REPLACE "if (config.createUserDirectory)\n    {\n        createUserDirectory();\n    }" "" suffix "${suffix}")
string(REPLACE "refresh_wtlist();\n        refresh_patchlist();" "refresh_wtlist();" suffix "${suffix}")
set(paths [=[datapath = fs::u8path(suppliedDataPath);
    userDataPath = datapath / "dpiano-user";
    localAppDataPath = userDataPath;
    ]=])
set(generated "${CMAKE_CURRENT_BINARY_DIR}/SurgeStorage.cpp")
file(CONFIGURE OUTPUT "${generated}" CONTENT "@prefix@@paths@@suffix@" @ONLY)
list(REMOVE_ITEM sources SurgeStorage.cpp)
list(APPEND sources "${generated}")

# Keep the vendored sources pristine. Wrap the three Lua entry points only.
foreach(unit LuaSupport.cpp dsp/modulators/FormulaModulationHelper.cpp dsp/WavetableScriptEvaluator.cpp)
    set(original "${SURGE_SOURCE_DIR}/src/common/${unit}")
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${original}")
    file(READ "${original}" source)
    set(budget 100000)
    if(unit STREQUAL "dsp/WavetableScriptEvaluator.cpp")
        set(budget 2000000)
    endif()
    string(REPLACE "lua_pcall(" "callWithBudget(${budget}, " source "${source}")
    set(generated "${CMAKE_CURRENT_BINARY_DIR}/${unit}")
    file(CONFIGURE OUTPUT "${generated}" CONTENT "#include \"@CMAKE_CURRENT_SOURCE_DIR@/LuaBudget.h\"\n@source@" @ONLY)
    list(REMOVE_ITEM sources "${unit}")
    list(APPEND sources "${generated}")
endforeach()
set_property(TARGET surge-common PROPERTY SOURCES "${sources}")

# Factory impulse responses are FLAC. Use dr_flac under its public domain option.
include(FetchContent)
FetchContent_Declare(dr_libs
    GIT_REPOSITORY https://github.com/mackron/dr_libs.git
    GIT_TAG dfbebc36e7a17a0f9511798c1bd77d96f0e74413
    GIT_SUBMODULES ""
    SOURCE_SUBDIR headers_only)
FetchContent_MakeAvailable(dr_libs)

add_library(surge_jni SHARED SurgeJNI.cpp FactoryImpulse.cpp)
target_include_directories(surge_jni PRIVATE ${JNI_INCLUDE_DIRS} ${dr_libs_SOURCE_DIR})
target_link_libraries(surge_jni PRIVATE surge::surge-common)
get_directory_property(surge_options DIRECTORY "${SURGE_SOURCE_DIR}" COMPILE_OPTIONS)
target_compile_options(surge_jni PRIVATE ${surge_options})
# Run Surge's full evaluator offline on the shipped additive scripts. The interactive
# Lua budget is too short for the high-resolution tables' harmonic sums.
add_executable(surge_factory_waves FactoryWaves.cpp
    "${SURGE_SOURCE_DIR}/src/common/dsp/WavetableScriptEvaluator.cpp")
target_link_libraries(surge_factory_waves PRIVATE surge::surge-common surge-lua-src)
target_compile_options(surge_factory_waves PRIVATE ${surge_options})
add_custom_target(generate_surge_waves
    COMMAND surge_factory_waves "${SURGE_SOURCE_DIR}/resources/data/wavetables"
            "${CMAKE_BINARY_DIR}/generated-waves"
    DEPENDS surge_factory_waves VERBATIM)
add_dependencies(surge_jni generate_surge_waves)
set_target_properties(surge_jni PROPERTIES
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/bin/$<0:>"
    LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/bin/$<0:>")
