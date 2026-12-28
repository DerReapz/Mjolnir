// Stands in for Mjolnir.exe: writes the arguments it was started with to %MJOLNIR_SHARE_TEST_OUT% or args.txt beside it.
#include <windows.h>
#include <shellapi.h>
#include <fstream>
#include <string>
int WINAPI wWinMain(HINSTANCE, HINSTANCE, PWSTR, int) {
    int n = 0;
    LPWSTR* a = CommandLineToArgvW(GetCommandLineW(), &n);
    std::wstring out = std::wstring(a[0]) + L".args.txt";
    std::ofstream f(out.c_str(), std::ios::binary);
    for (int i = 1; i < n; i++) {
        char buf[8192];
        WideCharToMultiByte(CP_UTF8, 0, a[i], -1, buf, sizeof buf, nullptr, nullptr);
        f << buf << "\n";
    }
    return 0;
}
