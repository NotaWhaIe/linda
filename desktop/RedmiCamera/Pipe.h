#pragma once
// Each request consumes one private local pipe connection. Enumeration opens none.
inline bool ReadPipeFrame(BYTE* pixels, DWORD length, bool audio = false)
{
    wil::unique_hfile pipe(CreateFileW(audio ? LR"(\\.\pipe\LindaMic-356bc143)" : LR"(\\.\pipe\LindaRedmi-356bc143)", GENERIC_READ, 0,
        nullptr, OPEN_EXISTING, FILE_FLAG_OVERLAPPED | SECURITY_SQOS_PRESENT | SECURITY_IDENTIFICATION, nullptr));
    if (!pipe) return false;
    wil::unique_handle ready(CreateEventW(nullptr, TRUE, FALSE, nullptr));
    if (!ready) return false;
    OVERLAPPED op{};
    op.hEvent = ready.get();
    DWORD n = 0;
    if (!ReadFile(pipe.get(), pixels, length, &n, &op)) {
        if (GetLastError() != ERROR_IO_PENDING) return false;
        if (!GetOverlappedResultEx(pipe.get(), &op, &n, 45, FALSE)) {
            CancelIoEx(pipe.get(), &op);
            GetOverlappedResult(pipe.get(), &op, &n, TRUE);
            return false;
        }
    }
    return n == length;
}
