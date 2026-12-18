package com.jessetech.logiscope.bind;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiChat;
import net.minecraft.client.gui.GuiScreen;
import net.minecraftforge.client.event.GuiScreenEvent;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.input.Keyboard;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * 输入层：判断"玩家此刻是不是在打字"，决定快捷键要不要让路。
 *
 * 【1.12.2 能拿到什么，拿不到什么】
 * 另外三条线有 `GuiScreenEvent.KeyboardKeyPressedEvent` / `KeyboardCharTypedEvent`
 * 与 `Screen#getFocused()` 焦点 API。**1.12.2 都没有**：`GuiScreenEvent` 的
 * `KeyboardInputEvent` 连按键号都不带，`GuiScreen` 也没有焦点概念。
 * 但 Forge 1.12.2 给 `GuiScreen#handleInput()` 打过补丁（javap 核实），
 * 这正是本线"判断这次按键有没有被界面当字符吃掉"的唯一可用信号：
 *
 * <pre>
 * while (Keyboard.next()) {
 *     this.keyHandled = false;
 *     if (EVENT_BUS.post(new KeyboardInputEvent.Pre(this))) continue;   // 取消 → 跳过这一条
 *     this.handleKeyboardInput();     // 读 Keyboard.getEventCharacter()/getEventKey() → keyTyped(...)
 *     if (this.equals(mc.currentScreen) && !this.keyHandled) {
 *         EVENT_BUS.post(new KeyboardInputEvent.Post(this));           // 只有"没被界面标成已处理"才发
 *     }
 * }
 * </pre>
 *
 * 于是在 `Pre` 里可以读到这条事件的真实字符（`Keyboard.getEventCharacter()`），
 * 而 **`Post` 有没有发出来** 告诉我们界面有没有把这次按键标成 `keyHandled`：
 * AE2 rv6 的终端（`GuiMEMonitorable#keyTyped`）在搜索框吃掉一个字符时正是 `keyHandled = inside`，
 * 其它模组（JEI、本模组自己的浮层面板 `PanelInput`）吃掉按键的方式是取消 `Pre` ——
 * 取消时 `Post` 同样不会发。所以"没有 `Post`" == "这次按键被界面/浮层吃掉了"。
 *
 * 【判据】
 *   1. **功能键（F1–F12 等）永远不挡**：不产生字符，不可能是"打字"的一部分
 *      （默认快捷键就是 F9）。
 *   2. 没有界面开着 → 不挡。
 *   3. 有界面开着 + 非功能键 → **只有当这一 tick 里界面确实收到并吃掉了"可打印字符"时才让路**：
 *        · 字符条件与 `ChatAllowedCharacters.isAllowedCharacter` 一致（>= ' '、!= 127、!= 167），
 *          这也是 `GuiTextField#textboxKeyTyped` 决定收不收字符的同一判据；
 *        · `Pre` 阶段先按"会被吃掉"记（因为 `Pre` 被取消时根本走不到 `Post`）；
 *        · 若随后收到 `Post`（= 界面没把 `keyHandled` 置真、且界面没换）⇒ 改成"没被吃掉"。
 *
 * 效果：AE 终端（默认 `SearchBoxMode.AUTOSEARCH`，失焦时也会被按键抢焦）里按字母 / 数字 / 符号
 * 都会被搜索框吃掉 ⇒ 让路；箱子 / 熔炉这类没有文本输入的界面按同一个键不会被吃掉 ⇒ 快捷键照常开面板。
 * 聊天（{@link GuiChat}）和一批"直接吃字符但从不置 keyHandled、信号 A 看不见"的原版文本框界面
 * 仍然无条件让路（见 {@link #ALWAYS_YIELD_VANILLA}）。
 *
 * 【为什么不用反射去读 buttonList 找 GuiTextField】
 * 1.12.2 生产运行时是 SRG 命名：`GuiScreen.buttonList` 在 jar 里叫 `field_146292_n`、
 * `GuiTextField.isFocused` 也有映射名。**按名字反射 MC 的字段/方法 dev 能过、装进实例必扑空**
 * （本项目在 1.20.1 线为此栽过两次）。所以宁可用上面这条事件判据，也不去反射 MC 的私有细节。
 *
 * 【已知边界】
 *   · 第三方界面若自己吃字符却**既不取消 Pre 也不置 keyHandled**，信号 A 会判成"没被吃掉" ⇒ 快捷键触发。
 *     要覆盖它们得再补"反射找聚焦 GuiTextField"那一路（本线不用，原因见上）或把类名加进白名单。
 *   · 数字键 1–9 在"空手 + 鼠标悬停槽位"时会被 `GuiContainer#checkHotbarKeys` 先吃掉（换快捷栏），
 *     那条路同样不置 keyHandled ⇒ 判成"没被吃掉" ⇒ 面板会弹（同时快捷栏也确实换了）。
 *   · 只认"可打印字符"：功能键 / 方向键 / Tab 这些不产生字符的键在有界面时也照常触发快捷键。
 */
public final class TextInputGuard {

    /**
     * 原版里"会吃输入、但从不把 keyHandled 置真"的界面（信号 A 看不见它们）。
     * 用全限定类名比对：都是原版 1.12.2 客户端类，字符串避免编译期依赖。
     * 其中 `GuiChat` 另由 {@code instanceof} 直接挡，这里不重复列。
     * `GuiControls`（设置 → 控制 → 按键绑定）不在吃字符，但它的 `keyTyped` 把按下的键
     * 当作"要绑定的键"直接收下（同样不置 keyHandled）—— 改键时按热键字母会误开面板，所以一并让路。
     */
    private static final Set<String> ALWAYS_YIELD_VANILLA = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "net.minecraft.client.gui.GuiCommandBlock",
            "net.minecraft.client.gui.GuiControls",
            "net.minecraft.client.gui.GuiCreateWorld",
            "net.minecraft.client.gui.GuiCustomizeWorldScreen",
            "net.minecraft.client.gui.GuiFlatPresets",
            "net.minecraft.client.gui.GuiPageButtonList",
            "net.minecraft.client.gui.GuiRepair",
            "net.minecraft.client.gui.GuiScreenAddServer",
            "net.minecraft.client.gui.GuiScreenCustomizePresets",
            "net.minecraft.client.gui.GuiScreenServerList",
            "net.minecraft.client.gui.GuiWorldEdit",
            "net.minecraft.client.gui.inventory.GuiContainerCreative",
            "net.minecraft.client.gui.inventory.GuiEditCommandBlockMinecart",
            "net.minecraft.client.gui.inventory.GuiEditSign",
            "net.minecraft.client.gui.inventory.GuiEditStructure"
    )));

    // ------------------------------------------------------------------
    // 本 tick 的键盘事件记录（由 KeyBindings 的 KeyboardInputEvent 监听器写）
    // ------------------------------------------------------------------

    /** 本 tick 界面是否收到过"可打印字符"的键盘事件 */
    private static boolean printableCharSeen;

    /** 该字符事件是否被界面/浮层消费掉（Pre 先置 true；收到 Post 才改成 false） */
    private static boolean printableCharConsumed;

    /** 当前这条事件是不是可打印字符事件（Pre→Post 成对出现，用来在 Post 里对号） */
    private static boolean currentEventPrintable;

    private TextInputGuard() {
    }

    // ------------------------------------------------------------------
    // 每 tick 复位 / 事件入口（由 KeyBindings 转发）
    // ------------------------------------------------------------------

    /** 每客户端 tick START 调用：清掉上一 tick 的记录（界面输入在本 tick 稍后才处理） */
    public static void beginTick() {
        printableCharSeen = false;
        printableCharConsumed = false;
        currentEventPrintable = false;
    }

    /**
     * 每条键盘事件进界面前的入口。
     *
     * 注册在 LOWEST 且 receiveCanceled = true：别的模组（JEI、本模组浮层面板 PanelInput）
     * 会以更高优先级取消事件来"吃掉"这一条，取消后 Post 不会发 ——
     * 所以这里先按"会被吃掉"记，并且必须能看见被取消的事件。
     */
    public static void onGuiKeyboardPre(GuiScreenEvent.KeyboardInputEvent.Pre event) {
        char ch = Keyboard.getEventCharacter();
        // 与 ChatAllowedCharacters#isAllowedCharacter 同一个判据（GuiTextField 就按它决定收不收）
        boolean printable = ch >= ' ' && ch != 127 && ch != 167;
        currentEventPrintable = printable;
        if (printable) {
            printableCharSeen = true;
            printableCharConsumed = true;
        }
    }

    /** Post 只在"界面没把这次按键标成 keyHandled"时才会发出来（见类注释） */
    public static void onGuiKeyboardPost(GuiScreenEvent.KeyboardInputEvent.Post event) {
        if (currentEventPrintable) {
            printableCharConsumed = false;
        }
        currentEventPrintable = false;
    }

    // ------------------------------------------------------------------
    // 判定
    // ------------------------------------------------------------------

    /**
     * 这个键要不要让路。
     *
     * @param keyCode LWJGL 的键码（{@code OPEN_SCOPE.getKeyCode()}）
     */
    public static boolean blocksHotkey(int keyCode) {
        if (isFunctionKey(keyCode)) {
            return false;   // 功能键不产生字符，永不让路
        }
        Minecraft mc = Minecraft.getMinecraft();
        GuiScreen screen = mc.currentScreen;
        if (screen == null) {
            return false;
        }
        // 聊天 / 命令输入：一定是打字
        if (screen instanceof GuiChat) {
            return true;
        }
        // 原版文本框界面：直接吃字符但不置 keyHandled，信号 A 看不见
        if (ALWAYS_YIELD_VANILLA.contains(screen.getClass().getName())) {
            return true;
        }
        // 其余界面：只有"这一 tick 里界面确实收到并吃掉了可打印字符"才让路
        return printableCharSeen && printableCharConsumed;
    }

    /** 功能键：LWJGL2 的 KEY_F1=59 … KEY_F12=88 */
    private static boolean isFunctionKey(int keyCode) {
        return (keyCode >= Keyboard.KEY_F1 && keyCode <= Keyboard.KEY_F12)
                || keyCode == Keyboard.KEY_NONE;
    }

    /** 保留给可能有调用方的签名（1.12.2 无 GuiScreen 参数版本） */
    @Deprecated
    public static boolean isTypingNow(@Nullable Object ignored) {
        Minecraft mc = Minecraft.getMinecraft();
        return mc.currentScreen instanceof GuiChat;
    }
}
