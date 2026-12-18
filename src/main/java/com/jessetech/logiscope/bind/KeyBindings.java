package com.jessetech.logiscope.bind;

import com.jessetech.logiscope.LogiScopeMod;
import com.jessetech.logiscope.collect.ContainerAccess;
import com.jessetech.logiscope.ui.ScopeScreen;
import org.lwjgl.input.Keyboard;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.util.math.BlockPos;
import com.jessetech.logiscope.compat.Dim;
import net.minecraft.world.World;
import net.minecraft.util.math.RayTraceResult;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.client.registry.ClientRegistry;
import net.minecraftforge.client.event.GuiScreenEvent;
import org.jetbrains.annotations.Nullable;

/**
 * 绑定层：把「按键」翻译成「打开/收起示波器面板的意图」。
 *
 * 关键逻辑路径 CP2 * vanilla 的 KeyBinding 只在【没有界面打开】时才会被 tick 消费。
 * 而本模组的核心场景恰恰是「玩家的容器界面开着」——
 * 此时按键被当前 GuiScreen 吃掉，KeyBinding 完全收不到。
 *
 * 解法：监听 GuiScreenEvent.KeyboardKeyPressedEvent.Pre。
 * 这个事件在 GuiScreen 处理按键【之前】触发，且可以 cancel，
 * 因此我们既能拿到按键，又能阻止它被原界面继续处理。
 *
 * 两个必须记住的坑 *
 * 坑 1：不要在输入框里抢键。
 *   玩家在 JEI 搜索框里打 "hopper"，那个 'o' 一样会走到这个事件里来。
 *   所以先判断"当前是不是有文本输入被聚焦"，是就完全不响应。
 *
 * 坑 2：KeyBinding#matches **不看修饰键**。
 *   源码只有一句比较：key.getType() == KEYSYM && key.getValue() == keyCode。
 *   所以把快捷键设成 Ctrl+O 毫无意义 —— 单独按 o 一样命中。
 *   真正的出路是换一个**根本不产生字符**的键（本项目最终用 F9）+ 上面的三层守卫。
 *
 * 早期：打开面板的入口从 1 条变成 3 条（需求第 3 条）*
 * ```
 * 按下 F9
 *   ├─ 面板已经开着            → 收起
 *   ├─ 容器界面开着            → 浮层压在它上面（根页）
 *   └─ 屏幕是空的（在世界上）  → 看准星：
 *        ├─ 不是容器方块实体          → 打开根页（选一个已创建的探针来看）
 *        └─ 是容器方块实体
 *             ├─ 会消费右键（有界面）  → 模拟一次真实右键把界面打开；界面一出现就压面板（根页）
 *             │                          （40 tick 内没等到界面 → 兜底当无界面，见下）
 *             └─ 不消费右键（无界面）  → **不发任何交互**，直接进创建流程（列表选格）
 * ```
 *
 * 目的很直白：**指着哪台设备按快捷键，就是在说"我要探测这一台"**，
 * 不用先右键开界面、再按快捷键、再在列表里找。
 *
 * 不能用 `getMenuProvider` 判有没有界面 *   那条判据连**原版熔炉**都判不出来（它不覆写 `getMenuProvider`），
 *   于是空手对着精妙存储 / MEK 熔炼工厂按 F9 会错进"无 GUI"分支。
 *   现在改成问"这个方块会不会消费一次右键"（`ProbeContext#wouldConsumeClick`），
 *   而且**判定为无界面时不发交互** —— 于是手里拿着扳手也绝不会误触工具。
 */
public final class KeyBindings {

    public static final String CATEGORY = "key.categories.logiscope";

    /** 长按连发的去抖窗口（tick）。20 tick = 1 秒 */
    private static final int REPEAT_GUARD_TICKS = 5;

    /** "模拟右键打开界面"之后，等界面出现的最大 tick 数（超时就当它没有界面） */
    private static final int PENDING_OPEN_TICKS = 40;

    /** 快捷键上一 tick 是否处于按下状态（1.16.5 没有 consumeClick，用边沿检测） */
    private static boolean scopeKeyWasDown;

    /** 上一次真正响应快捷键的 tick */
    private static long lastHotkeyTick = Long.MIN_VALUE / 2;

    /**
     * 已经发出"打开界面"的交互、正等服务端把界面交出来 —— 界面一出现就把探针面板压上去。
     *
     * 为什么必须跨 tick：只有服务端能开菜单（`ServerPlayer#openMenu` + OpenScreen 包），
     * 所以客户端发出交互之后，界面要到 1~3 tick 后才出现。那才是能压图层的时机
     * （见 {@link #onScreenInit}）。
     *
     * 超时兜底：到期还没界面 → 说明这个方块其实没有界面 → 走"无 GUI"的创建流程。
     */
    private static PendingOpen pendingOpen;

    private static final class PendingOpen {
        private final Dim dim;
        private final BlockPos pos;
        private final String name;
        private final long deadline;

        public PendingOpen(Dim dim, BlockPos pos, String name, long deadline) {
            this.dim = dim;
            this.pos = pos;
            this.name = name;
            this.deadline = deadline;
        }

        public Dim dim() {
            return dim;
        }

        public BlockPos pos() {
            return pos;
        }

        public String name() {
            return name;
        }

        public long deadline() {
            return deadline;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (o == null || getClass() != o.getClass()) {
                return false;
            }
            PendingOpen other = (PendingOpen) o;
            return java.util.Objects.equals(this.dim, other.dim) && java.util.Objects.equals(this.pos, other.pos) && java.util.Objects.equals(this.name, other.name) && java.util.Objects.equals(this.deadline, other.deadline);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(dim, pos, name, deadline);
        }

        @Override
        public String toString() {
            return "PendingOpen[" + "dim=" + dim + ", " + "pos=" + pos + ", " + "name=" + name + ", " + "deadline=" + deadline + "]";
        }

    }

    /**
     * 默认键位：`F9`。
     *
     * 为什么最后选了功能键，而不是符号键 * 候选的 `O`、`]` 都曾与输入框冲突：
     *   · `O`：在 JEI 搜索框里打 `hopper`，那个 `o` 直接弹面板
     *   · `]`：三层守卫能挡住大部分情况，但"在搜索框里打完字 → 点外面失焦 → 再按 `]`"
     *          这条路上仍然会多拦一次（守卫第 3 层的固有代价）
     * **功能键根本不产生字符**，键盘输入这条冲突通道从根上就不存在了。
     * 代价是 `F9` 离左手主键区远、笔记本上可能要按 Fn —— 换来的是"永不会误触发"。
     *
     * 三层守卫（TextInputGuard）保留着，保的是另外两种情况：
     *   1. 用户自己把快捷键改回字母/符号键
     *   2. 某些模组的输入框会把所有按键都吃掉（连 F 键也不放过）
     *
     * 改这个默认值**不会**影响已经存过的老绑定 —— 按键绑定会被写进
     *   `run/options.txt`（形如 `key_logiscope.key.open_scope:key.keyboard.right.bracket`），
     *   那份存档优先。所以换了默认值之后，要么删掉 options.txt 里那一行，
     *   要么在「选项 → 控制」里手动重绑。
     */
    public static final KeyBinding OPEN_SCOPE = new KeyBinding(
            "logiscope.key.open_scope",
            Keyboard.KEY_F9,
            CATEGORY);

    private KeyBindings() {
    }

    /**
     * 由主类在 preInit 里调用。
     *
     * 1.12.2 只有一条总线（{@code MinecraftForge.EVENT_BUS}），没有 mod 总线；
     * 快捷键要在这一代用 {@code ClientRegistry} 注册（1.19+ 才是 RegisterKeyMappingsEvent）。
     */
    public static void register() {
        ClientRegistry.registerKeyBinding(OPEN_SCOPE);
        MinecraftForge.EVENT_BUS.register(KeyBindings.class);
    }

    /**
     * **1.12.2 的按键路线：只有一条 —— 每客户端 tick 轮询键盘。**
     *
     * 为什么不能像另外三条线那样拦 GuiScreen 的按键事件：
     *   1.12.2 的 {@code GuiScreenEvent} 家族只有 7 个成员，
     *   而 {@code KeyboardInputEvent} **不携带按键信息**（javap 实测：只有一个
     *   {@code (GuiScreen)} 构造器，没有任何 getter）⇒ 拦了也不知道按了什么。
     *
     * 轮询的额外好处：界面开着也有效（{@code KeyBinding.isPressed()} 只消费队列，
     * 界面开着时没人消费 → 那条路在这一代**不能用来做托盘快捷键**）。
     *
     * 代价：每个客户端 tick 调一次 {@code Keyboard.isKeyDown}（微秒级），
     * 以及必须自己做"按下沿"判定（见 {@code scopeKeyWasDown}）。
     */
    private static void handleHotkey(Minecraft mc, long now) {
        GuiScreen screen = mc.currentScreen;

        // 正在打字就让路（1.12.2 没有焦点 API，判定见 TextInputGuard）
        if (TextInputGuard.blocksHotkey(OPEN_SCOPE.getKeyCode())) {
            return;
        }

        // 面板已经开着 → 再按一次就是收起（开关语义）。
        // ★ 浮层模式下**面板不是 currentScreen**（父容器才是），所以判据是 activePanel()。
        ScopeScreen open = ScopeScreen.activePanel();
        if (open != null) {
            lastHotkeyTick = now;
            open.closeScope();
            return;
        }

        // 有外部容器界面 → 压一层浮层，原界面继续画在下面
        if (ContainerAccess.hasForeignContainerOpen() && !isOwnInventoryScreen(screen)) {
            lastHotkeyTick = now;
            ScopeScreen.openOverlay(mc, ScopeScreen.Page.ROOT, -1);
            return;
        }

        // 剩下的是"有界面但不是容器界面"（自己的背包、聊天、模组的自绘界面）：
        // 准星在界面打开时不可信地指向某处，所以这一支不做准星判定，直接开根页。
        if (screen != null) {
            lastHotkeyTick = now;
            ScopeScreen.openStandalone(mc, ScopeScreen.Page.ROOT, -1);
            return;
        }

        lastHotkeyTick = now;
        openFromCrosshair(mc);
    }

    /**
     * 每条键盘事件进界面前：让守卫记下"这一条有没有产生可打印字符"。
     *
     * LOWEST + receiveCanceled：必须排在别的模组（JEI、本模组的浮层面板 `PanelInput`，
     * 它们优先级是 HIGHEST）之后，并且即使事件被它们取消也要能看到 ——
     * 被取消就等于"被界面/浮层吃掉了"，`Post` 不会再来（依据见 {@link TextInputGuard} 类注释）。
     */
    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public static void onGuiKeyboardPre(GuiScreenEvent.KeyboardInputEvent.Pre event) {
        TextInputGuard.onGuiKeyboardPre(event);
    }

    /** 每条键盘事件处理完之后：界面没把 keyHandled 置真时才会发 Post（见 TextInputGuard 类注释） */
    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public static void onGuiKeyboardPost(GuiScreenEvent.KeyboardInputEvent.Post event) {
        TextInputGuard.onGuiKeyboardPost(event);
    }

    /**
     * 每客户端 tick：推进"等服务端开界面"的超时，并轮询快捷键。
     *
     * 1.12.2 的 {@code TickEvent} 同样每 tick 发两次（START / END）：
     *   · START（在 `runTick` 最前面，早于界面的 `handleInput`）→ 复位守卫的本 tick 键盘记录；
     *   · END（在 `runTick` 末尾，晚于界面的 `handleInput`）→ 轮询快捷键。
     * 这个先后顺序是 {@code KeyboardInputEvent} 记录能被本 tick 读到前提（FML `onPre/postClientTick` 位置已核实）。
     */
    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            TextInputGuard.beginTick();
            return;
        }
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.player == null) {
            return;
        }
        expirePendingOpen(mc);

        // 自己做按下沿检测（按住只算一次，松开后才重新武装）
        boolean down = Keyboard.isKeyDown(OPEN_SCOPE.getKeyCode());
        boolean clicked = down && !scopeKeyWasDown;
        scopeKeyWasDown = down;
        if (!clicked) {
            return;
        }

        long now = LogiScopeMod.probes().currentTick();
        // 连发去抖：5 tick（=0.25 秒）内只认一次
        if (now - lastHotkeyTick < REPEAT_GUARD_TICKS) {
            return;
        }
        handleHotkey(mc, now);
    }

    // ==================================================================
    // 准星判定（需求第 3 条）
    // ==================================================================

    /**
     * 没有容器界面时按快捷键的完整分支。
     *
     * 注意 `Minecraft#tick` 里 `gameRenderer.pick(1.0F)` 是**无条件**每 tick 调一次的
     * （在 screen 判断之前），所以只要世界加载着，`mc.objectMouseOver` 就是这一 tick 的准星结果，
     * 不需要我们自己去射线检测。
     */
    private static void openFromCrosshair(Minecraft mc) {
        if (mc.world == null) {
            ScopeScreen.openStandalone(mc, ScopeScreen.Page.ROOT, -1);
            return;
        }
        RayTraceResult hit = ProbeContext.crosshairBlock(mc);
        if (hit == null) {
            // 准星上没有方块 → 打开根目录，选一个已创建的探针来监测
            ScopeScreen.openStandalone(mc, ScopeScreen.Page.ROOT, -1);
            return;
        }

        BlockPos pos = hit.getBlockPos();

        // 探测资格：有方块实体即可 —— 无容器的 BE 走
        //   "无容器格，可监测 NBT"。不是目标就**绝对不发交互**：
        //   非目标方块（拉杆、门、按钮……普通非 BE 方块）一个包都不发。
        if (!ProbeContext.isProbeTarget(mc.world, pos)) {
            ScopeScreen.openStandalone(mc, ScopeScreen.Page.ROOT, -1);
            return;
        }

        String name = ProbeContext.blockName(mc.world, pos);

        // "有没有界面"：静态判据（快，能直接肯定）+ "会不会消费右键"（准）//   但模拟右键只对**真容器**做（isContainerLike = IInventory/ItemHandler）//   床 / 告示牌这类"有 BE 但没容器"的方块如果也模拟右键，对床按 F9 会
        //   真的触发睡觉 —— 右键模拟的资格必须比探测资格更严。
        boolean containerLike = ProbeContext.isContainerLike(mc.world, pos);
        boolean hasGui = containerLike && (ProbeContext.hasMenuProvider(mc.world, pos)
                || ProbeContext.wouldConsumeClick(mc.world, pos, hit, mc.player));

        if (!hasGui) {
            // 无 GUI 的容器（机械手这类）→ 直接进入这台设备的创建流程。
            // 没有菜单 → 可视化选格用不了，选格页会自动切成"列表选格"。
            ScopeScreen.openWorldCreate(mc, Dim.of(mc.world), pos.toImmutable(), name);
            return;
        }

        // 有界面：只有服务端能开菜单，所以必须模拟一次真实右键。
        if (!ProbeContext.tryOpenContainerGui(mc, hit)) {
            // 手上物品会抢走这次右键（覆写了 onItemUseFirst 的工具）→ 不冒险，
            // 退回根页并提示用户空手再试。
            ScopeScreen.openStandalone(mc, ScopeScreen.Page.ROOT, -1);
            ScopeScreen.flashOnOpen("logiscope.flash.hand_blocks_use");
            return;
        }
        pendingOpen = new PendingOpen(Dim.of(mc.world), pos.toImmutable(), name,
                LogiScopeMod.probes().currentTick() + PENDING_OPEN_TICKS);
    }

    /**
     * 等服务端开界面的超时兜底。
     *
     * 到期还没界面 → 说明这个方块其实没有界面（但"会不会消费右键"误判成有了，
     * 例如某台机器右键会做别的事）。这时按"无 GUI"处理：直接进创建流程。
     * 不这么做的话这个标志会一直挂着，导致用户**下一次正常开任何容器时面板自己弹出来**。
     */
    private static void expirePendingOpen(Minecraft mc) {
        PendingOpen p = pendingOpen;
        if (p == null || LogiScopeMod.probes().currentTick() <= p.deadline()) {
            return;
        }
        pendingOpen = null;
        // 这 2 秒里玩家可能自己开了别的界面（背包、聊天…）。那种情况下不要硬抢屏幕。
        if (mc.currentScreen != null || mc.world == null) {
            return;
        }
        // 探测资格已放宽到"有 BE" —— 这里同步放宽（模拟右键误判
        // 超时兜底也该对无容器 BE 生效）
        if (ProbeContext.isProbeTarget(mc.world, p.pos())) {
            ScopeScreen.openWorldCreate(mc, p.dim(), p.pos(), p.name());
        }
    }

    /**
     * 由 GuiScreenEvent.InitGuiEvent.Post 调用：
     *   1. 容器界面初始化完成时，把它和"玩家右键的那个方块"关联起来，得到持久身份（维度 + 坐标）
     *   2. 如果是我们刚刚模拟右键开出来的界面，顺手把探针面板压上去
     *
     * 这是"关掉界面之后还能找回来"的唯一可靠时机，见 ContainerAnchor 的类注释。
     */
    @SubscribeEvent
    public static void onScreenInit(GuiScreenEvent.InitGuiEvent.Post event) {
        GuiScreen screen = event.getGui();
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.player == null) {
            return;
        }
        if (screen instanceof GuiContainer) {
            // ★ 传 Container 对象本身，不传 windowId：这一代 InitGuiEvent.Post 触发时
            //   windowId 还没被 handleOpenWindow 赋值（恒 0），详见 ContainerAnchor 类注释
            GuiContainer containerScreen = (GuiContainer) screen;
            ContainerAnchor.onContainerScreenOpened(containerScreen.inventorySlots);
        }

        // 我们自己弹出/收起的界面不算"服务端给出的答复"；
        // 玩家自己的背包界面也不算（那是他在这几 tick 里顺手按 E 打开的，与本次交互无关）。
        if (pendingOpen != null && !(screen instanceof ScopeScreen) && !isOwnInventoryScreen(screen)) {
            pendingOpen = null;
            // 此刻 Minecraft#setScreen 已经把 mc.currentScreen 赋成这个界面了
            // （它先赋值、再调 init，而 Init.Post 在 init 末尾发），所以压图层的父界面正确。
            ScopeScreen.openOverlay(mc, ScopeScreen.Page.ROOT, -1);
        }
    }

    /**
     * 当前界面是不是"玩家自己的背包界面"。
     *
     * 单人的生存背包走 player.openContainer == player.container，{@link ContainerAccess}
     * 已经排除了；但**创造模式的背包不走它** —— 它有自己的创造容器，
     * 于是「openContainer != container」为真，会被误判成"外部设备"。
     * 实测表现：创造模式里在背包界面按快捷键会弹出面板（面板上还会列出一堆
     * 创造物品标签页的内容）。这不是崩溃，但语义是错的。
     *
     * ★ 1.16.5 的坑：不能用 "instanceof GuiContainer" 来排除。
     *   这一代 GuiContainer 是**所有容器界面的抽象基类**：
     *     GuiContainer
     *       ├ ChestScreen（箱子 / 熔炉 / 各种模组设备界面）
     *       └ DisplayEffectsScreen
     *            ├ InventoryScreen（生存背包）
     *            └ CreativeScreen（创造背包）
     *   按基类排除＝把**箱子界面也排除掉**，于是箱子里的 F9 会走 openStandalone
     *   → displayGuiScreen → 触发 ChestScreen.onClose() → **容器被关掉**
     *   （实测现象："打开箱子按 F9，箱子界面被关闭"）。
     *
     * 所以这里问行为、不问类名：**这个界面绑定的容器就是玩家自己的背包容器**。
     * 箱子界面的容器是 ChestContainer ≠ player.container，自然不算背包。
     */
    private static boolean isOwnInventoryScreen(@Nullable GuiScreen screen) {
        if (!(screen instanceof GuiContainer)) {
            return false;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.player == null) {
            return false;
        }
        return ((GuiContainer) screen).inventorySlots == mc.player.inventoryContainer;
    }
}
