// The Windows Share panel starts this program when "Mjolnir" is chosen. It reads what was shared, starts Mjolnir.exe with
// it (a running Mjolnir takes it over) and exits. The Java app can't be the share target itself: it can't read the
// shared data. Lives in <install folder>\app\resources\share\.
#include <windows.h>
#include <string>
#include <vector>
#include <winrt/Windows.ApplicationModel.h>
#include <winrt/Windows.ApplicationModel.Activation.h>
#include <winrt/Windows.ApplicationModel.DataTransfer.h>
#include <winrt/Windows.ApplicationModel.DataTransfer.ShareTarget.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Storage.h>

using namespace winrt;
using namespace winrt::Windows::ApplicationModel;
using namespace winrt::Windows::ApplicationModel::Activation;
using namespace winrt::Windows::ApplicationModel::DataTransfer;

// CreateProcess takes at most 32,767 characters; what doesn't fit is left out.
static constexpr size_t MAX_COMMAND = 32000;

/** Quotes [arg] so that CommandLineToArgvW gives it back unchanged. */
static std::wstring quoteArg(std::wstring_view arg) {
    std::wstring out = L"\"";
    size_t slashes = 0;
    for (wchar_t c : arg) {
        if (c == L'\\') { slashes++; continue; }
        out.append(c == L'"' ? slashes * 2 + 1 : slashes, L'\\');
        slashes = 0;
        out += c;
    }
    out.append(slashes * 2, L'\\');
    return out + L"\"";
}

/** <install folder>\Mjolnir.exe, from this program's own <install folder>\app\resources\share\MjolnirShare.exe. */
static std::wstring mjolnirExe() {
    std::wstring path(32768, L'\0');
    path.resize(GetModuleFileNameW(nullptr, path.data(), static_cast<DWORD>(path.size())));
    for (int i = 0; i < 4; i++) path.resize(path.find_last_of(L'\\'));
    return path + L"\\Mjolnir.exe";
}

static std::vector<std::wstring> sharedItems(DataPackageView const& data) {
    std::vector<std::wstring> items;
    if (data.Contains(StandardDataFormats::StorageItems())) {
        // An item without a path (made up by the other app) can't be handed over.
        for (auto const& item : data.GetStorageItemsAsync().get()) if (!item.Path().empty()) items.emplace_back(item.Path());
    }
    if (!items.empty()) return items;
    if (data.Contains(StandardDataFormats::WebLink())) items.emplace_back(data.GetWebLinkAsync().get().AbsoluteUri());
    else if (data.Contains(StandardDataFormats::Text())) items.emplace_back(L"--shared-text=" + std::wstring(data.GetTextAsync().get()));
    return items;
}

static bool startMjolnir(std::vector<std::wstring> const& items) {
    std::wstring exe = mjolnirExe(), command = quoteArg(exe);
    for (auto const& item : items) {
        std::wstring next = L" " + quoteArg(item);
        if (command.size() + next.size() <= MAX_COMMAND) command += next;
    }
    AllowSetForegroundWindow(ASFW_ANY);
    STARTUPINFOW si{ sizeof(si) };
    PROCESS_INFORMATION pi{};
    if (!CreateProcessW(exe.c_str(), command.data(), nullptr, nullptr, FALSE, 0, nullptr, nullptr, &si, &pi)) return false;
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    return true;
}

int WINAPI wWinMain(HINSTANCE, HINSTANCE, PWSTR, int) {
    try {
        init_apartment();
        auto args = AppInstance::GetActivatedEventArgs();
        if (!args || args.Kind() != ActivationKind::ShareTarget) return 2;
        auto operation = args.as<ShareTargetActivatedEventArgs>().ShareOperation();
        try {
            if (startMjolnir(sharedItems(operation.Data()))) { operation.ReportCompleted(); return 0; }
            operation.ReportError(L"Mjolnir couldn't be started.");
        } catch (hresult_error const&) {
            operation.ReportError(L"Mjolnir couldn't read what was shared.");
        }
        return 1;
    } catch (...) {
        return 1;
    }
}
