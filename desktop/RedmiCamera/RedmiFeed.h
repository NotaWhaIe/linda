#pragma once
#include "Pipe.h"
inline HRESULT ReadRedmiFrame(IMFSample* sample)
{
    constexpr DWORD size = 960 * 720 * 3 / 2;
    wil::com_ptr_nothrow<IMFMediaBuffer> buffer;
    RETURN_IF_FAILED(sample->GetBufferByIndex(0, &buffer));
    BYTE* pixels = nullptr;
    DWORD capacity = 0;
    RETURN_IF_FAILED(buffer->Lock(&pixels, &capacity, nullptr));
    {
        auto unlock = wil::scope_exit([&]{ buffer->Unlock(); });
        RETURN_HR_IF(MF_E_BUFFERTOOSMALL, capacity < size);
        if (!ReadPipeFrame(pixels, size)) {
            memset(pixels, 16, 960 * 720);
            memset(pixels + 960 * 720, 128, size - 960 * 720);
        }
    }
    return buffer->SetCurrentLength(size);
}
