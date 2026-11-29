cmake_minimum_required(VERSION 3.25)
# Check the actual generated model on every Verilation. A new compiler, RTL change
# or instrumentation can introduce more scheduling regions, edge triggers, or
# clock-dependent combinational work. Use ordinary eval() until that output has
# been inspected and compared against the monolithic model.
file(GLOB model_sources "${model_dir}/${model}*.cpp")
set(manifest "")
foreach(source IN LISTS model_sources)
  get_filename_component(name "${source}" NAME)
  file(READ "${source}" contents)
  string(SHA256 hash "${contents}")
  string(APPEND manifest "${name} ${hash}\n")
endforeach()
string(SHA256 signature "${manifest}")
set(known_signatures
  "d1fa8cf8975546e179d2d744466dc9d0fbd66ace0de320bc128d2af23de37bbf" # Windows CPU
  "9b8b365df9217fbe80f8eed6d62c520dde68b6999f3e75ea5ad66cce5267f4d4" # Windows PPU
  "18af80ba9ee52232d871f6b1c12c361769de902b529ddb629d2d1203f569275c" # Linux CPU
  "d074449fe4392697e8ec90ccd1ea6d4c4fbe032526b72a303d134a59ec99f17e" # Linux PPU
)

set(verified 0)
set(idle_ppu 0)
set(edge "${model}___024root___nba_sequent__TOP__0")
if(signature IN_LIST known_signatures)
  set(verified 1)
  message(STATUS "${model}: using verified rising-edge schedule")
else()
  message(STATUS "${model}: using public eval() for unrecognized model ${signature}")
endif()
if(model STREQUAL "VSplitPpuConsole")
  set(idle_source "// No specialized PPU schedule for this model.\n")
  if(verified)
    # Compile a second copy of the same edge with the six external strobes held
    # low. The guard in split_clock_model.hpp.in selects it at runtime.
    set(idle_ppu 1)
    file(READ "${model_dir}/${model}___024root__0.cpp" source)
    string(FIND "${source}" "void ${edge}(${model}___024root* vlSelf) {" start)
    string(SUBSTRING "${source}" ${start} -1 body)
    string(FIND "${body}" "\n}" end)
    string(SUBSTRING "${body}" 0 ${end} body)
    string(REPLACE "${edge}(" "idlePpuEdge(" body "${body}")
    string(REGEX REPLACE "vlSelfRef\\.(reset|load|ppuReadStart|ppuWriteStart|ppuRead|ppuWrite)([^a-zA-Z0-9_])"
      "0U\\2" body "${body}")
    set(idle_source "#include \"${model}__pch.h\"\n${body}\n}\n")
  endif()
  get_filename_component(output_dir "${output}" DIRECTORY)
  file(WRITE "${output_dir}/idle_ppu.cpp" "${idle_source}")
endif()
configure_file("${CMAKE_CURRENT_LIST_DIR}/split_clock_model.hpp.in" "${output}" @ONLY)
