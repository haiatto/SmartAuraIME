package dev.smartaura.ime;

// Shizuku（shell 権限）の別プロセスで動く仮想マウス
interface IMouseService {
    void destroy() = 16777114; // Shizuku の決まりで予約された番号
    void report(int buttons, int dx, int dy, int wheel) = 1;
    void keyevent(int keycode) = 2;
    void combo(int mods, int keycode) = 4; // 組み合わせキー。mods: 1=Ctrl 2=Shift 4=Alt 8=Meta
    void setKeyboard(boolean on) = 3; // 仮想の USB キーボードをつなぐ／外す
}
