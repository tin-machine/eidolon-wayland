// A physical-key frontend for the same Termux Fcitx instance configuration as foot.
// stdin carries three network-order words per request. stdout carries length-prefixed JSON.
#include <arpa/inet.h>
#include <array>
#include <cerrno>
#include <iostream>
#include <memory>
#include <unistd.h>
#include <fcitx-utils/event.h>
#include <fcitx-utils/eventdispatcher.h>
#include <fcitx/addonmanager.h>
#include <fcitx/candidatelist.h>
#include <fcitx/event.h>
#include <fcitx/inputcontext.h>
#include <fcitx/inputcontextmanager.h>
#include <fcitx/inputpanel.h>
#include <fcitx/instance.h>
#include <nlohmann/json.hpp>

using Json = nlohmann::json;

static bool reply(const Json &value) {
    auto bytes = value.dump();
    if (bytes.size() > 65536) return false;
    uint32_t size = htonl(bytes.size());
    std::cout.write(reinterpret_cast<const char *>(&size), sizeof(size));
    return bool(std::cout.write(bytes.data(), bytes.size()).flush());
}

static fcitx::KeySym symbol(int code) {
    static constexpr fcitx::KeySym special[] = {
        FcitxKey_Return, FcitxKey_BackSpace, FcitxKey_Tab, FcitxKey_Escape,
        FcitxKey_Up, FcitxKey_Down, FcitxKey_Left, FcitxKey_Right,
        FcitxKey_Home, FcitxKey_End, FcitxKey_Page_Up, FcitxKey_Page_Down,
        FcitxKey_Delete, FcitxKey_Insert
    };
    if (code <= -1 && code >= -14) return special[-code-1];
    if (code <= -21 && code >= -32) return static_cast<fcitx::KeySym>(FcitxKey_F1 - code - 21);
    return code > 0 && code <= 0x10ffff ? fcitx::Key::keySymFromUnicode(code) : FcitxKey_None;
}

class TerminalContext final : public fcitx::InputContext {
public:
    explicit TerminalContext(fcitx::InputContextManager &manager)
        : InputContext(manager, "eidolon-terminal") {
        created();
        setCapabilityFlags(fcitx::CapabilityFlag::Preedit);
    }
    ~TerminalContext() override { destroy(); }

    bool request(int kind, int code, uint32_t arg) {
        bool used = true;
        if (kind == 0) {
            auto sym = symbol(code);
            if (sym == FcitxKey_None || arg > 7) return false;
            fcitx::KeyStates mods;
            if (arg & 1) mods |= fcitx::KeyState::Ctrl;
            if (arg & 2) mods |= fcitx::KeyState::Alt;
            if (arg & 4) mods |= fcitx::KeyState::Shift;
            fcitx::Key key(sym, mods);
            fcitx::KeyEvent down(this, key, false), up(this, key, true);
            forwarded = false;
            used = keyEvent(down) && !forwarded;
            keyEvent(up);
        } else if (kind == 1) {
            auto list = inputPanel().candidateList();
            if (arg == revision && list && code >= 0 && code < list->size())
                list->candidate(code).select(this);
        } else {
            return false;
        }
        auto list = inputPanel().candidateList();
        Json candidates = Json::array();
        if (list) for (int i = 0; i < list->size() && i < 32; ++i)
            candidates.push_back(list->candidate(i).text().toString());
        auto preedit = inputPanel().clientPreedit().toString();
        if (preedit.empty()) preedit = inputPanel().preedit().toString();
        bool sent = reply({{"revision", ++revision}, {"used", used}, {"commit", committed},
                           {"preedit", preedit}, {"candidates", candidates},
                           {"cursor", list ? list->cursorIndex() : -1}});
        committed.clear();
        return sent;
    }
private:
    std::string committed;
    uint32_t revision = 0;
    bool forwarded = false;
    const char *frontend() const override { return "eidolon-terminal"; }
    void commitStringImpl(const std::string &text) override { committed += text; }
    void forwardKeyImpl(const fcitx::ForwardKeyEvent &event) override { if (!event.isRelease()) forwarded = true; }
    void deleteSurroundingTextImpl(int, unsigned int) override {}
    void updatePreeditImpl() override {}
};

int main(int argc, char **argv) {
    fcitx::Instance instance(argc, argv);
    instance.addonManager().registerDefaultLoader(nullptr);
    std::unique_ptr<TerminalContext> context;
    std::unique_ptr<fcitx::EventSourceIO> input;
    std::array<uint32_t, 3> packet{};
    size_t offset = 0;
    instance.eventDispatcher().schedule([&] {
        if (!instance.addonManager().addon("mozc", true)) { instance.exit(); return; }
        context = std::make_unique<TerminalContext>(instance.inputContextManager());
        context->focusIn();
        instance.setCurrentInputMethod(context.get(), "mozc", true);
        if (instance.inputMethod(context.get()) != "mozc" || !reply({{"version", 1}})) {
            instance.exit(); return;
        }
        input = instance.eventLoop().addIOEvent(STDIN_FILENO, fcitx::IOEventFlag::In,
            [&](auto *, int fd, auto) {
                auto n = read(fd, reinterpret_cast<char *>(packet.data()) + offset, sizeof(packet) - offset);
                if (n < 0 && (errno == EINTR || errno == EAGAIN)) return true;
                if (n <= 0) { instance.exit(); return false; }
                offset += n;
                if (offset == sizeof(packet)) {
                    offset = 0;
                    if (!context->request(ntohl(packet[0]), static_cast<int32_t>(ntohl(packet[1])), ntohl(packet[2]))) {
                        instance.exit(); return false;
                    }
                }
                return true;
            });
    });
    instance.exec();
}
