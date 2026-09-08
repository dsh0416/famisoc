#include "VNativeSmoke.h"
#include "verilated.h"
#ifdef _WIN32
#define API __declspec(dllexport)
#else
#define API __attribute__((visibility("default")))
#endif
extern "C" API int native_smoke() {
    VerilatedContext context;
    VNativeSmoke model(&context);
    auto tick = [&] { model.clock=0; model.eval(); model.clock=1; model.eval(); };
    model.reset=1; tick(); model.reset=0;
    tick(); tick(); tick();
    return model.value;
}
