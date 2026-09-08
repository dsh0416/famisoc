#include "model.h"
#ifdef _WIN32
#define NOMINMAX
#include <windows.h>
#include <shobjidl.h>
#include <wincodec.h>
#include <wrl/client.h>
#include <string>
#include <vector>
#include <thread>
using Microsoft::WRL::ComPtr;
struct Apartment { HRESULT hr = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED); ~Apartment() { if(SUCCEEDED(hr)) CoUninitialize(); } };
static std::wstring wide(const char* text) {
    int n = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, text, -1, nullptr, 0);
    if(n <= 0) return {};
    std::wstring result(n, 0);
    MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, text, -1, result.data(), n);
    return result;
}
static int choose_rom_sta(char* output, uint32_t capacity) {
    try {
        Apartment apartment;
        if(FAILED(apartment.hr)) return -1;
        ComPtr<IFileOpenDialog> dialog;
        if(FAILED(CoCreateInstance(CLSID_FileOpenDialog, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&dialog)))) return -1;
        COMDLG_FILTERSPEC filter = {L"NES ROM", L"*.nes"};
        dialog->SetFileTypes(1, &filter);
        HRESULT hr = dialog->Show(nullptr);
        if(hr == HRESULT_FROM_WIN32(ERROR_CANCELLED)) return 0;
        if(FAILED(hr)) return -1;
        ComPtr<IShellItem> item;
        if(FAILED(dialog->GetResult(&item))) return -1;
        PWSTR path = nullptr;
        if(FAILED(item->GetDisplayName(SIGDN_FILESYSPATH, &path))) return -1;
        int n = WideCharToMultiByte(CP_UTF8, 0, path, -1, output, capacity, nullptr, nullptr);
        CoTaskMemFree(path);
        return n > 0 ? 1 : -1;
    } catch (...) { return -1; }
}
int fami_choose_rom(char* output, uint32_t capacity) {
    // SDL3's renderer can initialize COM as MTA on the window thread. The
    // Windows file dialog requires its own STA, with no SDL calls on that thread.
    try {
        int result = -1;
        std::thread dialog([&] { result = choose_rom_sta(output, capacity); });
        dialog.join();
        return result;
    } catch (...) { return -1; }
}
int fami_png(const char* path, const uint8_t* rgba, uint32_t width, uint32_t height) {
    if(!path || !rgba || !width || !height || width > 8192 || height > 8192) return -1;
    try {
        Apartment apartment;
        if(FAILED(apartment.hr) && apartment.hr != RPC_E_CHANGED_MODE) return -1;
        ComPtr<IWICImagingFactory> factory; ComPtr<IWICStream> stream;
        ComPtr<IWICBitmapEncoder> encoder; ComPtr<IWICBitmapFrameEncode> frame;
        if(FAILED(CoCreateInstance(CLSID_WICImagingFactory, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&factory)))) return -1;
        const auto filename = wide(path);
        if(filename.empty() || FAILED(factory->CreateStream(&stream)) || FAILED(stream->InitializeFromFilename(filename.c_str(), GENERIC_WRITE))) return -1;
        if(FAILED(factory->CreateEncoder(GUID_ContainerFormatPng, nullptr, &encoder)) || FAILED(encoder->Initialize(stream.Get(), WICBitmapEncoderNoCache))) return -1;
        if(FAILED(encoder->CreateNewFrame(&frame, nullptr)) || FAILED(frame->Initialize(nullptr)) || FAILED(frame->SetSize(width,height))) return -1;
        WICPixelFormatGUID format = GUID_WICPixelFormat32bppBGRA;
        if(FAILED(frame->SetPixelFormat(&format)) || format != GUID_WICPixelFormat32bppBGRA) return -1;
        std::vector<BYTE> bgra(rgba,rgba+width*height*4);
        for(size_t i=0;i<bgra.size();i+=4) std::swap(bgra[i],bgra[i+2]);
        if(FAILED(frame->WritePixels(height, width*4, width*height*4, bgra.data())) || FAILED(frame->Commit()) || FAILED(encoder->Commit())) return -1;
        return 0;
    } catch (...) { return -1; }
}
#else
#include <gtk/gtk.h>
#include <cstring>
int fami_choose_rom(char* output, uint32_t capacity) {
    if(!gtk_init_check(nullptr,nullptr)) return -1;
    auto* dialog = gtk_file_chooser_dialog_new("Open ROM", nullptr, GTK_FILE_CHOOSER_ACTION_OPEN,
        "Cancel", GTK_RESPONSE_CANCEL, "Open", GTK_RESPONSE_ACCEPT, nullptr);
    auto* filter = gtk_file_filter_new(); gtk_file_filter_set_name(filter,"NES ROM");
    gtk_file_filter_add_pattern(filter,"*.nes"); gtk_file_chooser_add_filter(GTK_FILE_CHOOSER(dialog),filter);
    int result = 0;
    if(gtk_dialog_run(GTK_DIALOG(dialog)) == GTK_RESPONSE_ACCEPT) {
        char* path = gtk_file_chooser_get_filename(GTK_FILE_CHOOSER(dialog));
        if(path && strlen(path) < capacity) { strcpy(output,path); result = 1; } else result = -1;
        g_free(path);
    }
    gtk_widget_destroy(dialog);
    while(gtk_events_pending()) gtk_main_iteration();
    return result;
}
int fami_png(const char* path, const uint8_t* rgba, uint32_t width, uint32_t height) {
    if(!path || !rgba || !width || !height || width > 8192 || height > 8192) return -1;
    auto* image = gdk_pixbuf_new_from_data(rgba,GDK_COLORSPACE_RGB,TRUE,8,width,height,width*4,nullptr,nullptr);
    if(!image) return -1;
    gboolean ok = gdk_pixbuf_save(image,path,"png",nullptr,nullptr);
    g_object_unref(image); return ok ? 0 : -1;
}
#endif
