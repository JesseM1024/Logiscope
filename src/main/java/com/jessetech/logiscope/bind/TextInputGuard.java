package com.jessetech.logiscope.bind;

import com.jessetech.logiscope.LogiScopeMod;
import net.minecraft.client.gui.widget.Widget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.gui.IGuiEventListener;
import net.minecraft.client.gui.screen.Screen;
import net.minecraftforge.client.event.GuiScreenEvent;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;

import java.lang.reflect.Method;

/**
 * 输入层：判断"玩家此刻是不是正在打字"。
 *
 * 为什么需要单独一个类 * 快捷键的默认键位哪怕选得再小心，只要它是**能被打出来的字符**，
 * 就一定会和搜索框打架。所以必须主动判断"当前有没有输入框在接手键盘"。
 *
 * 这里做了**三层**守卫，从准到糙，任何一层命中就不抢键：
 *
 *   1) 原版契约 —— Screen#getFocused() / children() 里的 TextFieldWidget
 *      覆盖所有走 Screen 焦点机制的文本框（原版背包搜索框、大多数模组输入框）
 *
 *   2) 第三方浮层搜索框的公开 API —— 目前接 JEI
 *      JEI 的搜索框（mezz.jei.gui.input.GuiTextFieldFilter）**本身是 TextFieldWidget**，
 *      但它不挂进 screen.getEventListeners()，而是自己管输入（createInputHandler），
 *      所以第 1 层看不见它。好在 JEI 暴露了公开 API：
 *        mezz.jei.api.runtime.IIngredientListOverlay#hasKeyboardFocus()
 *      用反射调用，**零编译期依赖**：没装 JEI 就静静跳过。
 *
 *   3) 通用兜底 —— "上一个字符事件被界面吃掉了"
 *      核实过 KeyboardHandler#charTyped 的实现：
 *        if (ForgeHooksClient.onScreenCharTypedPre(...)) return;   // 被 cancel → 不发 Post
 *        if (screen.charTyped(...)) return;                   // 被控件吃掉 → 不发 Post
 *        ForgeHooksClient.onScreenCharTypedPost(...);              // 只有没人接手才发 Post
 *      所以 **Pre 发过、Post 没跟上来 ⇒ 上一个字符被某处消费了 ⇒ 有输入框在接手**。
 *      这条对任何模组都成立。
 *
 * 第 3 层的正确写法（勿改回累计计数）*   **不要用累计计数**。一个被吃掉的字符会在差值上留下**永久的 +1**，
 *   之后每个未被吃掉的字符同时给两个计数各 +1，差值只会原地保持、**永远不会归零**。
 *   后果：在任何输入框里打过一次字之后，快捷键就**永久失效**。
 *
 *   正确写法是一个布尔量：Pre 时置 true，Post 真的来了就置回 false。
 *   因为 Pre/Post 在同一次调用里同步跑完，所以一个字符事件结束时它恰好等于
 *   "这个字符有没有被吃掉"。而 KeyPressed 在 charTyped **之前**触发，
 *   于是按键那一刻读到的是"上一个字符的结果"。
 *
 * 布尔量必须配"焦点快照"——只配 TTL 不够 *   "字符被吃掉"只证明**当时**有东西在接手键盘，不证明**现在**还在接手。
 *   所以吃字符那一刻要顺手把 `Screen#getListener()` 记下来，判定时与当前焦点比对：
 *     · 焦点变了（例如 AE 终端里打完筛选词按 Enter 失焦：焦点从搜索框变成 null）
 *       ⇒ 输入已经结束 ⇒ 立刻放行，快捷键当帧就能用，不必再等时效窗口；
 *     · 焦点没变（JEI / REI / EMI 这类自管输入、不挂进界面控件列表的浮层搜索框，
 *       打字期间焦点恒为 null）⇒ 快照不变，保护照旧；
 *     · 换了界面（`screen != lastCharScreen`）⇒ 快照失效，直接放行。
 *
 * TTL 的取舍 *   `CONSUMED_CHAR_TTL` 只服务"看不见焦点"的浮层搜索框：连续打字的键间隔远小于它，
 *   只要还在敲就一直拦得住；一旦停手，0.5 秒后快捷键即可用。
 *   还有一类残留在"焦点没变、但玩家已经不想打字了"：有些界面的自绘网格点一下不会让搜索框失焦，
 *   这一支没有别的信号可用，只能靠这个窗口自愈——所以窗口要短，不能是几秒。
 *
 * 默认键位已经换成 F9（见 KeyBindings）*   F 键不产生字符，所以这一层对默认键位其实用不上 —— 它保的是"用户把快捷键
 *   改成字母/符号键"以及"某些模组把所有按键都吃掉"这两种情况。
 */
public final class TextInputGuard {

    /** 第 3 层的时效窗口（tick）。10 tick = 0.5 秒 */
    private static final int CONSUMED_CHAR_TTL = 10;

    /**
     * 上一个字符事件有没有被界面消费掉。
     * Pre 时先置 true（假设被吃掉），Post 真的发出来了就说明没人接手，置回 false。
     */
    private static boolean lastCharConsumed;

    /** 上一次字符事件发生在哪一 tick，用来做时效窗口 */
    private static long lastCharTick;

    /** 吃字符那一刻的界面；换界面后快照失效，第 3 层不再作数 */
    @Nullable
    private static Screen lastCharScreen;

    /**
     * 吃字符那一刻 `Screen#getListener()` 拿到的控件。
     * null 表示当时谁都没有可见焦点（JEI / REI / EMI 这类自管输入的浮层搜索框就是这样）。
     */
    @Nullable
    private static IGuiEventListener lastCharFocusOwner;

    private TextInputGuard() {
    }

    // ------------------------------------------------------------------
    // 事件入口（由主类注册到游戏总线）
    // ------------------------------------------------------------------

    public static void onCharTypedPre(GuiScreenEvent.KeyboardCharTypedEvent.Pre event) {
        lastCharConsumed = true;
        lastCharTick = LogiScopeMod.probes().currentTick();
        // 焦点快照：吃字符那一刻谁拿着焦点，判定时要和它比对（见类注释）
        Screen screen = event.getGui();
        lastCharScreen = screen;
        lastCharFocusOwner = screen.getListener();
    }

    public static void onCharTypedPost(GuiScreenEvent.KeyboardCharTypedEvent.Post event) {
        // Post 发出来了 = 这个字符没有人接手
        lastCharConsumed = false;
    }

    // ------------------------------------------------------------------
    // 判定
    // ------------------------------------------------------------------

    /** 玩家此刻是不是在打字？是的话快捷键要让路。 */
    public static boolean isTypingNow(@Nullable Screen screen) {
        return hasVanillaTextFocus(screen) || JeiSearchProbe.hasKeyboardFocus() || lastCharWasConsumed(screen);
    }

    /**
     * 这个按键该不该被"正在打字"挡下。
     *
     * 【功能键永不挡】（2026-10-22，1.16.5 实机踩坑后加）
     * 功能键（F1–F25）不产生字符，**不可能是"打字"的一部分**，挡它没有任何好处。
     * 而挡它有一个实实在在的坏处：AE2 8.x 的终端界面**一打开就把焦点交给搜索框**
     * （`MEMonitorableScreen#init`：`isAutoFocus = terminalSearchMode ∈ {AUTOSEARCH*}`，
     * 出厂配置就是 `AUTOSEARCH`，于是紧接着 `setListener(searchField)`），
     * 守卫第 1 层把"有文本框聚焦"一律当成"玩家在打字" ⇒
     * **在 AE 终端里按 F9 永远没反应**（实测症状：F9 呼不出面板）。
     * 15.x / 19.x 的 AE 不再自动聚焦搜索框，所以这个问题只在 8.x 暴露，
     * 但判据本身与哪个模组无关：不产生字符的键，天然不属于输入框。
     *
     * 唯一的例外：**JEI 搜索框有键盘焦点时，功能键也让路** ——
     * 那一层是"玩家确实正在 JEI 里打字"（JEI 浮层搜索框不挂在 Screen children 里，
     * 第 1 层看不见，只能靠这个探针），此时弹面板会打断输入。
     * AE 终端的自动聚焦走的是第 1 层，不经过这里，所以 AE 里按 F9 照常能开面板。
     *
     * 代价（写在明处）：真有哪个模组的输入框把 F9 当自己的快捷键，这里会抢走它。
     * 那属于模组冲突，宁可让用户的 LogiScope 能用 —— 而且用户随时可以改快捷键。
     */
    public static boolean blocksHotkey(@Nullable Screen screen, int keyCode) {
        if (isFunctionKey(keyCode)) {
            // 功能键豁免第 1 层（见上：AE2 8.x 自动聚焦），但不豁免 JEI 输入焦点
            return JeiSearchProbe.hasKeyboardFocus();
        }
        return isTypingNow(screen);
    }

    /** GLFW 的功能键（F1 = 290 … F25 = 314） */
    private static boolean isFunctionKey(int keyCode) {
        return keyCode >= GLFW.GLFW_KEY_F1 && keyCode <= GLFW.GLFW_KEY_F25;
    }

    /**
     * 第 1 层：原版契约。
     *
     * 主判据是 Screen#getFocused（Screen#mouseClicked 会把被点的子控件设成 focused），
     * 覆盖原版 TextFieldWidget。仍然保留类名兜底：少数模组的文本框不是 TextFieldWidget、
     * 也不一定走 Screen 焦点机制 —— 宁可漏触发一次快捷键，也不要在玩家打字时弹面板。
     */
    private static boolean hasVanillaTextFocus(@Nullable Screen screen) {
        if (screen == null) {
            return false;
        }
        if (isTextLike(screen.getListener())) {
            return true;
        }
        for (IGuiEventListener child : screen.getEventListeners()) {
            if (child instanceof Widget && ((Widget) child).isFocused() && isTextLike(child)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTextLike(@Nullable IGuiEventListener listener) {
        if (listener == null) {
            return false;
        }
        if (listener instanceof TextFieldWidget) {
            return true;
        }
        String name = listener.getClass().getName();
        return name.contains("TextFieldWidget")
                || name.contains("TextField")
                || name.contains("SearchField")
                || name.contains("InputField")
                || name.contains("SearchBox");
    }

    /**
     * 第 3 层：上一个字符被界面吃掉了，且**焦点与吃字符时一致**、并仍在时效窗口内。
     * 焦点一变（失焦 / 转到别的控件）或换了界面，立即判定为"已经不在打字"，直接放行。
     */
    private static boolean lastCharWasConsumed(@Nullable Screen screen) {
        if (!lastCharConsumed || screen == null || screen != lastCharScreen) {
            return false;
        }
        // 焦点对象变了 ⇒ 输入已经结束（例如 AE 终端按 Enter 后焦点变成 null）
        if (screen.getListener() != lastCharFocusOwner) {
            return false;
        }
        return LogiScopeMod.probes().currentTick() - lastCharTick <= CONSUMED_CHAR_TTL;
    }

    // ------------------------------------------------------------------
    // 第 2 层：第三方浮层搜索框探针
    // ------------------------------------------------------------------

    /**
     * JEI 搜索框焦点探针。
     *
     * 只用反射，不引入 compileOnly 依赖 —— 这样"没装 JEI 也能跑"，
     * 也不会因为 JEI 换版本而在编译期就崩。JEI 用的是公开 API
     * （IIngredientListOverlay#hasKeyboardFocus + IJeiRuntime#getIngredientListOverlay），
     * 只有"拿运行时"的入口属于内部类 —— 而这个入口**按 JEI 世代换过位置**：
     *   · JEI 15+（1.20.1 / 1.21.1）：mezz.jei.common.Internal#getJeiRuntime()
     *   · JEI 7.x–9.x（1.16.5 / 1.18.2）：mezz.jei.Internal#getRuntime()
     * 所以 init() 里两个候选依次试；都找不到就永久关闭这一层。
     * （只认新版名会让 1.16.5 上这一层一次都不生效 —— 实测：JEI 搜索框里按下快捷键字母
     * 直接弹面板、字母打不进去。）
     *
     * 要给别的搜索类模组（REI / EMI 等）加支持，就在这里再写一个同样的小探针 */
    private static final class JeiSearchProbe {

        private static boolean initialised;
        private static boolean available;
        @Nullable
        private static Method getRuntime;
        @Nullable
        private static Method getIngredientListOverlay;
        @Nullable
        private static Method hasKeyboardFocus;

        private JeiSearchProbe() {
        }

        static boolean hasKeyboardFocus() {
            if (!initialised) {
                init();
            }
            if (!available) {
                return false;
            }
            try {
                Object runtime = getRuntime.invoke(null);
                if (runtime == null) {
                    return false;      // JEI 还没加载完 / 已卸载
                }
                Object overlay = getIngredientListOverlay.invoke(runtime);
                if (overlay == null) {
                    return false;
                }
                return Boolean.TRUE.equals(hasKeyboardFocus.invoke(overlay));
            } catch (Throwable t) {
                // 反射调用出问题就关掉这一层，绝不因为守卫本身把游戏搞崩
                available = false;
                LogiScopeMod.LOGGER.debug("[LogiScope] JEI 搜索框探针调用失败，已停用", t);
                return false;
            }
        }

        private static void init() {
            initialised = true;
            try {
                Class<?> runtimeType = Class.forName("mezz.jei.api.runtime.IJeiRuntime");
                Class<?> overlayType = Class.forName("mezz.jei.api.runtime.IIngredientListOverlay");
                getIngredientListOverlay = runtimeType.getMethod("getIngredientListOverlay");
                hasKeyboardFocus = overlayType.getMethod("hasKeyboardFocus");

                // 两个世代的入口（类名 + 方法名）：新版在前，旧版在后
                String[][] entries = {
                        {"mezz.jei.common.Internal", "getJeiRuntime"},
                        {"mezz.jei.Internal", "getRuntime"},
                };
                for (String[] entry : entries) {
                    try {
                        Class<?> internal = Class.forName(entry[0]);
                        getRuntime = internal.getMethod(entry[1]);
                        available = true;
                        LogiScopeMod.LOGGER.debug("[LogiScope] 已接入 JEI 搜索框焦点探针（{}#{}）",
                                entry[0], entry[1]);
                        return;
                    } catch (Throwable ignored) {
                        // 这个世代没有 → 试下一个候选
                    }
                }
                available = false;
                LogiScopeMod.LOGGER.debug("[LogiScope] 未检测到 JEI 搜索框 API，跳过该守卫");
            } catch (Throwable t) {
                available = false;
                LogiScopeMod.LOGGER.debug("[LogiScope] 未检测到 JEI 搜索框 API，跳过该守卫");
            }
        }
    }
}
