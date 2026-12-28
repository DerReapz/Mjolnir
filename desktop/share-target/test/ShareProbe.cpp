// Shares its argument (a link or the path of a file) the way a browser does, then picks "Mjolnir" in the panel through UI Automation. Exit code 0: picked.
#include <windows.h>
#include <shobjidl_core.h>
#include <uiautomation.h>
#include <fstream>
#include <string>
#include <vector>
#include <winrt/Windows.ApplicationModel.DataTransfer.h>
#include <shellapi.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Storage.h>
using namespace winrt;
using namespace winrt::Windows::ApplicationModel::DataTransfer;

static void pump(int ms) {
    ULONGLONG end = GetTickCount64() + ms;
    MSG m;
    while (GetTickCount64() < end) { while (PeekMessageW(&m, nullptr, 0, 0, PM_REMOVE)) { TranslateMessage(&m); DispatchMessageW(&m); } Sleep(10); }
}

int WINAPI wWinMain(HINSTANCE inst, HINSTANCE, PWSTR, int) try {
    init_apartment(apartment_type::single_threaded);
    int argc = 0;
    std::wstring what = CommandLineToArgvW(GetCommandLineW(), &argc)[1];
    std::vector<winrt::Windows::Storage::IStorageItem> files;
    if (what.rfind(L"https://", 0) != 0) {
        auto found = winrt::Windows::Storage::StorageFile::GetFileFromPathAsync(what);
        while (found.Status() == winrt::Windows::Foundation::AsyncStatus::Started) pump(20);
        files.push_back(found.GetResults());
    }
    std::wofstream log(L"probe.log");
    WNDCLASSW wc{}; wc.lpfnWndProc = DefWindowProcW; wc.hInstance = inst; wc.lpszClassName = L"probe"; RegisterClassW(&wc);
    HWND w = CreateWindowW(L"probe", L"Share probe", WS_OVERLAPPEDWINDOW | WS_VISIBLE, 50, 50, 700, 500, nullptr, nullptr, inst, nullptr);
    // Windows only gives focus to a program that had the last input: press Alt first.
    INPUT alt[2]{}; alt[0].type = alt[1].type = INPUT_KEYBOARD; alt[0].ki.wVk = alt[1].ki.wVk = VK_MENU; alt[1].ki.dwFlags = KEYEVENTF_KEYUP;
    SendInput(2, alt, sizeof(INPUT)); SetForegroundWindow(w); pump(1000);
    if (GetForegroundWindow() != w) { SetWindowPos(w, HWND_TOPMOST, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE);
        SetCursorPos(400, 400); INPUT in[2]{}; in[0].type = in[1].type = INPUT_MOUSE; in[0].mi.dwFlags = MOUSEEVENTF_LEFTDOWN; in[1].mi.dwFlags = MOUSEEVENTF_LEFTUP; SendInput(2, in, sizeof(INPUT)); pump(500); SetForegroundWindow(w); pump(1000); }
    log << L"in front " << (GetForegroundWindow() == w) << std::endl;
    auto interop = get_activation_factory<DataTransferManager, IDataTransferManagerInterop>();
    DataTransferManager dtm{ nullptr };
    check_hresult(interop->GetForWindow(w, guid_of<DataTransferManager>(), put_abi(dtm)));
    dtm.DataRequested([&](auto&&, DataRequestedEventArgs const& e) {
        auto d = e.Request().Data();
        d.Properties().Title(L"Example page");
        if (files.empty()) d.SetWebLink(winrt::Windows::Foundation::Uri(what));
        else d.SetStorageItems(files);
        log << L"data requested" << std::endl;
    });
    dtm.TargetApplicationChosen([&](auto&&, TargetApplicationChosenEventArgs const& e) { log << L"chosen " << e.ApplicationName().c_str() << std::endl; });
    check_hresult(interop->ShowShareUIForWindow(w));
    com_ptr<IUIAutomation> ui = create_instance<IUIAutomation>(CLSID_CUIAutomation);
    com_ptr<IUIAutomationElement> root; check_hresult(ui->GetRootElement(root.put()));
    VARIANT v; v.vt = VT_BSTR; v.bstrVal = SysAllocString(L"Mjolnir");
    com_ptr<IUIAutomationCondition> byName; check_hresult(ui->CreatePropertyConditionEx(UIA_NamePropertyId, v, PropertyConditionFlags_MatchSubstring, byName.put()));
    for (int i = 0; i < 20; i++) {
        pump(1000);
        com_ptr<IUIAutomationElement> hit;
        root->FindFirst(TreeScope_Descendants, byName.get(), hit.put());
        if (!hit) continue;
        BSTR name; hit->get_CurrentName(&name); log << L"found " << name << std::endl;
        pump(2500); // the test takes a screenshot
        com_ptr<IUIAutomationInvokePattern> invoke;
        hit->GetCurrentPatternAs(UIA_InvokePatternId, IID_PPV_ARGS(invoke.put()));
        if (invoke) { log << L"invoke " << std::hex << invoke->Invoke() << std::endl; pump(8000); return 0; }
        RECT r; hit->get_CurrentBoundingRectangle(&r);
        SetCursorPos((r.left + r.right) / 2, (r.top + r.bottom) / 2);
        INPUT in[2]{}; in[0].type = in[1].type = INPUT_MOUSE; in[0].mi.dwFlags = MOUSEEVENTF_LEFTDOWN; in[1].mi.dwFlags = MOUSEEVENTF_LEFTUP;
        SendInput(2, in, sizeof(INPUT)); log << L"clicked" << std::endl; pump(8000); return 0;
    }
    log << L"Mjolnir never appeared" << std::endl;
    return 3;
} catch (hresult_error const& e) {
    std::wofstream(L"probe-error.log") << std::hex << static_cast<uint32_t>(e.code()) << L" " << e.message().c_str() << std::endl;
    return 4;
}
