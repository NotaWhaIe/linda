#include "pch.h"
#include <cstdio>

// Own the session for exactly the lifetime of the parent pipe.
int main()
{
    HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    if (FAILED(hr)) return 1;
    auto com = wil::scope_exit([]{ CoUninitialize(); });
    if (FAILED(MFStartup(MF_VERSION))) return 2;
    auto mf = wil::scope_exit([]{ MFShutdown(); });
    wil::com_ptr_nothrow<IMFVirtualCamera> camera;
    hr = MFCreateVirtualCamera(MFVirtualCameraType_SoftwareCameraSource,
        MFVirtualCameraLifetime_Session, MFVirtualCameraAccess_CurrentUser,
        L"webCameraRedmi", L"{356BC143-0D39-4508-B6D8-780DF093B583}", nullptr, 0, &camera);
    if (SUCCEEDED(hr)) hr = camera->Start(nullptr);
    printf("%08lX\n", static_cast<unsigned long>(hr));
    fflush(stdout);
    if (FAILED(hr)) return 3;
    getchar();
    return FAILED(camera->Shutdown()) ? 4 : 0;
}
