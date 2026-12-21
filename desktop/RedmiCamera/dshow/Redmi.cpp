#include <streams.h>
#include <ks.h>
#include <ksmedia.h>
#include <dvdmedia.h>
#include <wil/resource.h>
#include "../Pipe.h"
#include <new>

static const GUID FilterId = {0xd56bb69c,0x9a6f,0x4334,{0x9b,0x99,0xb7,0x4c,0x8e,0x02,0xc0,0x93}};
constexpr int width = 960, height = 720, bytes = width * height * 3 / 2;
constexpr REFERENCE_TIME duration = 666667;

class Pin final : public CSourceStream, public IAMStreamConfig, public IKsPropertySet {
    ULONGLONG start = 0;
    REFERENCE_TIME next = 0;
public:
    Pin(CSource* src, HRESULT* hr) : CSourceStream(NAME("Redmi capture"),hr,src,L"Capture") {}
    DECLARE_IUNKNOWN;
    STDMETHODIMP NonDelegatingQueryInterface(REFIID id, void** out) override {
        if (id == IID_IAMStreamConfig) return GetInterface((IAMStreamConfig*)this,out);
        if (id == IID_IKsPropertySet) return GetInterface((IKsPropertySet*)this,out);
        return CSourceStream::NonDelegatingQueryInterface(id,out);
    }
    HRESULT GetMediaType(CMediaType* mt) override {
        auto info = (VIDEOINFOHEADER*)mt->AllocFormatBuffer(sizeof(VIDEOINFOHEADER));
        if (!info) return E_OUTOFMEMORY;
        ZeroMemory(info,sizeof(*info));
        info->AvgTimePerFrame = duration;
        info->dwBitRate = bytes * 8 * 15;
        auto& b = info->bmiHeader;
        b.biSize = sizeof(b); b.biWidth = width; b.biHeight = height; b.biPlanes = 1;
        b.biCompression = MAKEFOURCC('N','V','1','2'); b.biBitCount = 12; b.biSizeImage = bytes;
        mt->SetType(&MEDIATYPE_Video);
        mt->SetSubtype(&MEDIASUBTYPE_NV12);
        mt->SetFormatType(&FORMAT_VideoInfo);
        mt->SetTemporalCompression(FALSE);
        mt->SetSampleSize(bytes);
        return S_OK;
    }
    HRESULT DecideBufferSize(IMemAllocator* allocator, ALLOCATOR_PROPERTIES* props) override {
        props->cBuffers = 3; props->cbBuffer = bytes; props->cbAlign = 1;
        ALLOCATOR_PROPERTIES actual{};
        HRESULT hr = allocator->SetProperties(props, &actual);
        return FAILED(hr) ? hr : actual.cbBuffer >= bytes ? S_OK : E_FAIL;
    }
    HRESULT OnThreadCreate() override { start = GetTickCount64(); next = 0; return S_OK; }
    HRESULT FillBuffer(IMediaSample* sample) override {
        auto elapsed = REFERENCE_TIME(GetTickCount64() - start) * 10000;
        if (next > elapsed) Sleep(DWORD((next - elapsed) / 10000));
        if (elapsed > next + duration) next = elapsed;
        BYTE* pixels = nullptr;
        if (sample->GetSize() < bytes || FAILED(sample->GetPointer(&pixels))) return E_FAIL;
        if (!ReadPipeFrame(pixels, bytes)) {
            memset(pixels,16,width*height);
            memset(pixels+width*height,128,bytes-width*height);
        }
        auto begin = next;
        next += duration;
        sample->SetTime(&begin,&next);
        sample->SetSyncPoint(TRUE);
        return sample->SetActualDataLength(bytes);
    }
    STDMETHODIMP SetFormat(AM_MEDIA_TYPE* mt) override {
        if (!mt) return E_POINTER;
        CMediaType type(*mt);
        return CheckMediaType(&type);
    }
    STDMETHODIMP GetFormat(AM_MEDIA_TYPE** out) override {
        if (!out) return E_POINTER;
        CMediaType type;
        HRESULT hr = GetMediaType(&type);
        if (FAILED(hr)) return hr;
        *out = CreateMediaType(&type);
        return *out ? S_OK : E_OUTOFMEMORY;
    }
    STDMETHODIMP GetNumberOfCapabilities(int* count,int* size) override {
        if (!count || !size) return E_POINTER;
        *count = 1; *size = sizeof(VIDEO_STREAM_CONFIG_CAPS); return S_OK;
    }
    STDMETHODIMP GetStreamCaps(int index,AM_MEDIA_TYPE** out,BYTE* data) override {
        if (index != 0) return S_FALSE;
        if (!data) return E_POINTER;
        auto caps = (VIDEO_STREAM_CONFIG_CAPS*)data;
        ZeroMemory(caps,sizeof(*caps));
        caps->guid = FORMAT_VideoInfo;
        caps->InputSize = caps->MinCroppingSize = caps->MaxCroppingSize =
            caps->MinOutputSize = caps->MaxOutputSize = SIZE{width,height};
        caps->MinFrameInterval = caps->MaxFrameInterval = duration;
        caps->MinBitsPerSecond = caps->MaxBitsPerSecond = bytes * 8 * 15;
        return GetFormat(out);
    }
    STDMETHODIMP Set(REFGUID,DWORD,LPVOID,DWORD,LPVOID,DWORD) override { return E_NOTIMPL; }
    STDMETHODIMP QuerySupported(REFGUID group,DWORD id,DWORD* support) override {
        if (group != AMPROPSETID_Pin || id != AMPROPERTY_PIN_CATEGORY) return E_NOTIMPL;
        if (support) *support = KSPROPERTY_SUPPORT_GET;
        return S_OK;
    }
    STDMETHODIMP Get(REFGUID group,DWORD id,LPVOID,DWORD,LPVOID data,DWORD len,DWORD* returned) override {
        if (FAILED(QuerySupported(group,id,nullptr))) return E_NOTIMPL;
        if (returned) *returned = sizeof(GUID);
        if (!data) return returned ? S_OK : E_POINTER;
        if (len < sizeof(GUID)) return E_INVALIDARG;
        *(GUID*)data = PIN_CATEGORY_CAPTURE;
        return S_OK;
    }
};
class Redmi final : public CSource {
public:
    Redmi(LPUNKNOWN outer,HRESULT* hr) : CSource(NAME("webCameraRedmi"),outer,FilterId) {
        if (!new(std::nothrow) Pin(this,hr)) *hr = E_OUTOFMEMORY;
    }
    static CUnknown* WINAPI Create(LPUNKNOWN outer,HRESULT* hr) {
        return new(std::nothrow) Redmi(outer,hr);
    }
};
static const GUID MicId = {0x60904d23,0xa434,0x4984,{0x93,0x36,0x54,0x94,0x6d,0xc0,0x9e,0x12}};
class MicPin final : public CSourceStream, public IKsPropertySet, public IAMStreamConfig {
    ULONGLONG start = 0;
    REFERENCE_TIME next = 0;
public:
    MicPin(CSource* src, HRESULT* hr) : CSourceStream(NAME("Redmi microphone"),hr,src,L"Capture") {}
    DECLARE_IUNKNOWN;
    STDMETHODIMP NonDelegatingQueryInterface(REFIID id, void** out) override {
        if (id == IID_IAMStreamConfig) return GetInterface((IAMStreamConfig*)this,out);
        if (id == IID_IKsPropertySet) return GetInterface((IKsPropertySet*)this,out);
        return CSourceStream::NonDelegatingQueryInterface(id,out);
    }
    HRESULT GetMediaType(CMediaType* mt) override {
        auto wave = (WAVEFORMATEX*)mt->AllocFormatBuffer(sizeof(WAVEFORMATEX));
        if (!wave) return E_OUTOFMEMORY;
        *wave = WAVEFORMATEX{WAVE_FORMAT_PCM,1,48000,96000,2,16,0};
        mt->SetType(&MEDIATYPE_Audio);
        mt->SetSubtype(&MEDIASUBTYPE_PCM);
        mt->SetFormatType(&FORMAT_WaveFormatEx);
        mt->SetTemporalCompression(FALSE);
        mt->SetSampleSize(2);
        return S_OK;
    }
    HRESULT DecideBufferSize(IMemAllocator* allocator, ALLOCATOR_PROPERTIES* props) override {
        props->cBuffers = 5; props->cbBuffer = 1920; props->cbAlign = 1;
        ALLOCATOR_PROPERTIES actual{};
        HRESULT hr = allocator->SetProperties(props, &actual);
        return FAILED(hr) ? hr : actual.cbBuffer >= 1920 ? S_OK : E_FAIL;
    }
    HRESULT OnThreadCreate() override { start = GetTickCount64(); next = 0; return S_OK; }
    HRESULT FillBuffer(IMediaSample* sample) override {
        auto elapsed = REFERENCE_TIME(GetTickCount64() - start) * 10000;
        if (next > elapsed) Sleep(DWORD((next - elapsed) / 10000));
        if (elapsed > next + 400000) next = elapsed;
        BYTE* pcm = nullptr;
        if (sample->GetSize() < 1920 || FAILED(sample->GetPointer(&pcm))) return E_FAIL;
        if (!ReadPipeFrame(pcm,1920,true)) memset(pcm,0,1920);
        auto begin = next;
        next += 200000;
        sample->SetTime(&begin,&next);
        sample->SetSyncPoint(TRUE);
        return sample->SetActualDataLength(1920);
    }
    STDMETHODIMP SetFormat(AM_MEDIA_TYPE* mt) override {
        if (!mt) return E_POINTER;
        CMediaType type(*mt);
        return CheckMediaType(&type);
    }
    STDMETHODIMP GetFormat(AM_MEDIA_TYPE** out) override {
        if (!out) return E_POINTER;
        CMediaType type;
        HRESULT hr = GetMediaType(&type);
        if (FAILED(hr)) return hr;
        *out = CreateMediaType(&type);
        return *out ? S_OK : E_OUTOFMEMORY;
    }
    STDMETHODIMP GetNumberOfCapabilities(int* count,int* size) override {
        if (!count || !size) return E_POINTER;
        *count = 1; *size = sizeof(AUDIO_STREAM_CONFIG_CAPS); return S_OK;
    }
    STDMETHODIMP GetStreamCaps(int index,AM_MEDIA_TYPE** out,BYTE* data) override {
        if (index != 0) return S_FALSE;
        if (!data) return E_POINTER;
        auto caps = (AUDIO_STREAM_CONFIG_CAPS*)data;
        ZeroMemory(caps,sizeof(*caps));
        caps->guid = FORMAT_WaveFormatEx;
        caps->MinimumChannels = caps->MaximumChannels = 1;
        caps->MinimumBitsPerSample = caps->MaximumBitsPerSample = 16;
        caps->MinimumSampleFrequency = caps->MaximumSampleFrequency = 48000;
        return GetFormat(out);
    }
    STDMETHODIMP Set(REFGUID,DWORD,LPVOID,DWORD,LPVOID,DWORD) override { return E_NOTIMPL; }
    STDMETHODIMP QuerySupported(REFGUID group,DWORD id,DWORD* support) override {
        if (group != AMPROPSETID_Pin || id != AMPROPERTY_PIN_CATEGORY) return E_NOTIMPL;
        if (support) *support = KSPROPERTY_SUPPORT_GET;
        return S_OK;
    }
    STDMETHODIMP Get(REFGUID group,DWORD id,LPVOID,DWORD,LPVOID data,DWORD len,DWORD* returned) override {
        if (FAILED(QuerySupported(group,id,nullptr))) return E_NOTIMPL;
        if (returned) *returned = sizeof(GUID);
        if (!data) return returned ? S_OK : E_POINTER;
        if (len < sizeof(GUID)) return E_INVALIDARG;
        *(GUID*)data = PIN_CATEGORY_CAPTURE;
        return S_OK;
    }
};

class Mic final : public CSource {
public:
    Mic(LPUNKNOWN outer,HRESULT* hr) : CSource(NAME("webMicrophoneRedmi"),outer,MicId) {
        if (!new(std::nothrow) MicPin(this,hr)) *hr = E_OUTOFMEMORY;
    }
    static CUnknown* WINAPI Create(LPUNKNOWN outer,HRESULT* hr) {
        return new(std::nothrow) Mic(outer,hr);
    }
};
CFactoryTemplate g_Templates[] = {
    {L"webCameraRedmi",&FilterId,Redmi::Create,nullptr,nullptr},
    {L"webMicrophoneRedmi",&MicId,Mic::Create,nullptr,nullptr}
};
int g_cTemplates = 2;
extern "C" BOOL WINAPI DllEntryPoint(HINSTANCE,DWORD,LPVOID);
BOOL WINAPI DllMain(HINSTANCE dll,DWORD reason,LPVOID arg) { return DllEntryPoint(dll,reason,arg); }
