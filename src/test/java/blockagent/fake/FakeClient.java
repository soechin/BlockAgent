package blockagent.fake;

import blockagent.game.tasks.TaskHarness;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ClientRecipeContainer;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.SelectableRecipe;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static blockagent.fake.Blank.blank;
import static blockagent.fake.Blank.get;
import static blockagent.fake.Blank.set;

/**
 * 不進遊戲時給任務用的客戶端：任務、步驟、動作、所有權追蹤與規矩都是正式程式，照常讀 {@link Minecraft} 的世界與玩家、
 * 照常經 {@code mc.gameMode} 出手；這裡只提供它們背後的東西，不替任務做判斷。
 *
 * <p><b>可信範圍（26.3）</b> 下列支援清單描述能執行的操作。部分驗證只代表有局部機制或替身測試依據。
 * <ul>
 * <li>已驗證：{@link GatePredictionTest} 與實機 gate_prediction 同測石地、空背包、面南，點南方兩格同向橡木柵欄門北面。
 *     核對預測、伺服器開門、回覆、結算與位置背包不變。反向開門與地面放置見 {@link PlacementContactTest}。未涵蓋伺服器拒絕或精確延遲。</li>
 * <li>部分驗證：走跳與碰撞、放挖與互動、預測結算、容器、傷害及物品使用。不可推論完整物理、掉落、耐久或網路時序。</li>
 * <li>腳本控制：伺服器延遲、拒絕與失聯、掉落表、釣魚咬鉤、生物行為與預設 FakeNav 的抵達。可驗任務反應。</li>
 * <li>不支援：完整光照、生物自然決策與真實封包傳輸。接正式 OwnNav 也只替換導航。</li>
 * </ul>
 *
 * <p><b>支援的範圍</b>：
 * <ul>
 * <li>右鍵點方塊({@code useItemOn})：手上是鋤頭(把 {@code #turns_into_farmland} 且上面是空氣的方塊變成耕地，javap 26.3 {@code BlockTransformers})
 *     或方塊物品(放在點擊面旁邊那格的預設狀態，能不能留在那裡問原版的 {@code BlockState.canSurvive})；
 *     點的是柵欄門就開關它({@code FenceGateBlock.useWithoutItem} 兩端都會切換 {@code OPEN}，手上拿什麼都一樣)。</li>
 * <li>挖方塊({@code startDestroyBlock}、{@code continueDestroyBlock}、{@code stopDestroyBlock})與掉落物。</li>
 * <li>對著視線用桶子({@code useItem})：照原版的視線找點到的格子，空桶撈起水源、滿桶倒在點擊面旁邊，客戶端先預測、伺服器到時照自己的世界處理
 *     (見 {@link FakeBlocks#useBucket})；伺服器可以不准({@link #refuseBuckets}、{@link #refusePours})。倒進可含水的方塊沒有做。</li>
 * <li>右鍵用手上的釣竿({@code useItem})：拋竿、浮標飛行與落水、咬鉤、收竿、漁獲進背包。</li>
 * <li>生物({@link #spawn}，走原版的建構式)、對牠按右鍵({@code interact})與打牠({@code attack})：伺服器怎麼反應由測試給
 *     ({@link #whenUsed}、{@link #whenAttacked})；生物沒有原版的 AI，要動由測試給：照劇本移({@link #eachTick}、{@link #move})、
 *     追著玩家打({@link #chases}，照 {@link FakeHealth} 扣血)、被食物吸引({@link #tempted}，引誘中斷後冷靜 100 tick)、
 *     被打後驚慌亂跑({@link #panics})，帶方塊碰撞、被擋住會繞路({@link FakeRoutes})；
 *     被玩家打中會照原版的力道往後滑，照原版的條件橫掃旁邊的生物({@link #swept})。生物之間不會互相擋。</li>
 * <li>拴繩：拿拴繩對生物按右鍵牽到手上、對牽著的按右鍵解開，點柵欄把牽著的綁到柱子上，伺服器端照原版處理(見 {@code FakeEntities.leash}、{@link FakeEntities#bind})；
 *     被拴住的生物跟著牽的人或柱子走、拉遠了被拉、太遠了繩子斷(見 {@link FakeEntities#tickLeashes})。</li>
 * <li>走路：測試指定幾個 tick 後到哪裡({@link #walkArrives})，或每格幾個 tick({@link #ticksPerBlock})沿路線逐格走到走得到的達標格裡離玩家最近的那一格
 *     (會上一格台階、往下跳最多 3 格，一路腳下要有東西踩，遇到關著、手開得了的門或柵欄門先開，正式的導航也會；鐵門當成牆)。
 *     走到一半地板被挖掉就照重力掉下去，落地後重新找路。不挖不墊就走不到時，照任務的路徑規則與規矩挖穿擋路的方塊
 *     (換上最快的工具、照原版的進度挖)、用快捷列的墊腳方塊原地墊高({@code Nav.SCAFFOLD_ITEMS})；還是沒有達標格就跟找不到路一樣，導航馬上停下(以正式尋路器 {@code RouteSearch} 算路)。
 *     找不到路({@link #noPath}，原因用 {@link #noPathBecause})與一直走卻到不了(都沒設定)也可由測試指定。</li>
 * <li>箱子({@link #chest})與熔爐({@link #furnace})：按右鍵後伺服器開畫面(原版的 {@code ChestMenu}、{@code FurnaceMenu})。客戶端與伺服器各一份畫面，
 *     伺服器另有一份背包：點格子照原版在客戶端先套用，狀態編號過期的點擊到了伺服器整包重送，伺服器可以不接受({@link #bounceClicks})；
 *     {@code closeContainer} 關畫面，游標上的東西與材料格由伺服器放回背包(見 {@link FakeChests})。熔爐不會自己燒，燃燒與進度由測試設定；伺服器給的經驗球沒有。
 *     客戶端的配方資料只有 {@link #knows} 給的鍛造與切石配方(見 {@link #sendRecipes})。</li>
 * <li>合成(工作台 {@link #craftingTable} 與背包的 2×2)：產物格照原版只有伺服器會算，伺服器的合成格一變就照測試給的原版配方({@link #knows})算、回送產物格；
 *     Shift 點產物格時客戶端只預測得到一份，伺服器照原版的 QUICK_MOVE 迴圈做到產物換了或背包滿了為止。
 *     關工作台時合成格剩下的東西由伺服器放回背包(見 {@link FakeChests})。</li>
 * <li>鍛造台({@link #smithingTable})：產物由伺服器照 {@link #knows} 給的鍛造配方算；裝飾紋樣配方要的動態登錄表沒有。</li>
 * <li>切石機({@link #stonecutter})：客戶端的選項清單照 {@link #knows} 給的切石配方建(只有顯示)，按選項送出按鈕
 *     ({@code handleInventoryButtonClick})，產物由伺服器算；Shift 取出同合成。</li>
 * <li>書台({@link #lectern})：開畫面就看得到書。</li>
 * <li>寫書：書本編輯封包({@code ServerboundEditBookPacket})到了伺服器才改書或署名成成書(見 {@link FakeWriting})；
 *     {@code mc.font} 是原版 {@code Font}，字寬照原版預設字型的 ASCII 點陣圖量(見 {@link FakeFont})。</li>
 * <li>告示牌({@link #sign})：伺服器與客戶端各一份方塊實體；伺服器照原版開編輯畫面(畫面只記在 {@code mc.gui}，不排版)，
 *     關畫面送出的文字由原版的 {@code SignBlockEntity.updateSignText} 收下，同一刻同步回客戶端(見 {@link FakeWriting})。
 *     那一格被換成別的方塊(例如 {@link #serverSets} 拆掉)，客戶端就讀不到它的方塊實體(照原版 {@code LevelChunk.setBlockState})。</li>
 * <li>附魔台({@link #enchantingTable})：伺服器的畫面照原版程式算三個選項與附魔(書櫃看伺服器的世界，選項看 {@link #enchantmentSeed})，扣的等級同步回客戶端。</li>
 * <li>釀造台({@link #brewingStand})：伺服器那側照原版每個 tick 吃燃料、倒數、釀好換瓶子(見 {@link FakeBrewing})，配方照 {@link #knows}。</li>
 * <li>鐵砧({@link #anvil})與砂輪({@link #grindstone})：開原版畫面，產物與花費照原版在客戶端算；關畫面時材料格由伺服器退回背包。
 *     伺服器取產物時照原版 {@code AnvilMenu.onTake} 擲碎裂(玩家的隨機數見 {@link #seed})；砂輪給的經驗球沒有(案例自己生成、{@link #awardXp})。</li>
 * <li>推擠：碰在一起的生物互相推開，生物碰到玩家時玩家被推開，被推的照速度帶著碰撞滑動(見 {@link FakeEntities#tickPushes})。</li>
 * <li>舉盾與弓箭：右鍵用手上的盾會舉起、放開使用鍵就放下；拿弓的生物照原版骷髏的節奏拉弓放箭、邊射邊走近、後退、橫移({@link #archer})，
 *     箭照原版飛行、帶著隨機偏差，打中玩家扣血、伺服器上舉著盾而且面對它就擋下；生物看到的是伺服器上晚 {@link #serverDelay} 的玩家(見 {@link FakeShooting})。</li>
 * <li>吃喝：右鍵用手上能吃喝的東西({@code CONSUMABLE})照原版開始吃、每 tick 倒數，放開使用鍵就停；吃完(少一個、停止使用、加飽食)由伺服器決定，這裡沒有，案例自己在那一刻做。</li>
 * <li>玩家血量：受傷照原版的難度縮放、盾、受傷冷卻，會自然回血、會餓，摔落會受傷(見 {@link FakeHealth})。</li>
 * <li>按鍵移動：正式的 {@code Body} 按的移動鍵是真的原版按鍵物件，玩家依它們照原版公式走動、跳躍、落下、撞牆、跨上半格台階、在水裡游、爬梯子(見 {@link FakeWalking#move})；
 *     主手武器的攻擊速度與傷害加成照原版每個 tick 更新。</li>
 * <li>區塊掃描({@code BlockScan})讀得到佈置的方塊。</li>
 * <li>區塊載入：預設每個區塊都載入了；{@link #unload} 讓客戶端那一柱照原版的空區塊讀成 {@code VOID_AIR}、{@code isLoaded} 為 false，伺服器的世界不變。</li>
 * <li>亮度：沒有光照引擎，方塊光與天空光一律 0(見 {@code FakeWorld.getBrightness})。</li>
 * <li>遊戲規則：只有 keepInventory，由 {@link #keepInventory} 給(單人世界的整合伺服器)；沒給時讀不到，跟連到別人的伺服器一樣。</li>
 * </ul>
 * 其他物品、上面沒列的容器與工作站都沒有；沒覆寫到的原版方法讀的是沒初始化的欄位(null、0、false)，結果不能信。
 *
 * <p><b>時序照原版</b>(javap 26.3)：
 * <ul>
 * <li>出手：{@code MultiPlayerGameMode.useItemOn} 不論本機有沒有預測出改變都送出封包，所以每一下都記在 {@link #sent}。
 *     預測出改變的格子記為「有預測」；通知所有權追蹤的條件照 {@code MultiPlayerGameModeMixin} 在 {@code useItemOn} 返回時的做法
 *     (那個 Mixin 出手前的規矩檢查這裡沒有，被規矩擋下的情境要進遊戲驗)。</li>
 * <li>{@link #serverDelay} 個 tick 後伺服器照<b>自己的世界</b>處理那一下，然後依序回送點擊格與 {@code clickedPos.relative(face)} 兩格
 *     ({@code ServerGamePacketListenerImpl.handleUseItemOn})，再送這一下的 ack(同一個 tick 的方塊更新之後)。</li>
 * <li>客戶端收到方塊更新：有預測的格子只記下伺服器的狀態、不套用，等 ack 才結算成最後收到的狀態(沒收到就是預測前的樣子)；
 *     沒有預測的格子立刻套用({@code ClientLevel.setServerVerifiedBlockState}、{@code handleBlockChangedAck})。
 *     兩種都在套用時經 {@code OwnershipTracker.onServerBlockState} 通知(由它通知執行中任務的 {@code WorldEvents.serverBlock})，與 {@code ClientLevelMixin} 相同。</li>
 * <li>背包只在容器畫面裡同步(見 {@link FakeChests})：其他預測消耗的東西被伺服器拒絕後要不要回來，由測試用 {@link #give} 安排。</li>
 * <li>挖方塊照 {@code MultiPlayerGameMode}：進度每 tick 加 {@code BlockState.getDestroyProgress}(原版算的，含工具與是否站在地上)，
 *     滿 1 那一下客戶端預測方塊消失並送出停手，之後停 5 tick 才累積下一格；開挖當下進度就滿 1 的立刻挖掉。換格子或放開左鍵送出中止。
 *     出手前的規矩檢查與挖掉後通知所有權追蹤照 {@code MultiPlayerGameModeMixin}。停手那一下到伺服器時方塊才真的消失、
 *     生成掉落物(要正確工具才掉的方塊沒拿對就不掉)，再回送那一格與 ack；伺服器不驗挖得夠不夠久，
 *     要模擬伺服器落後、晚幾個 tick 才挖掉時用 {@link #delaysDestroy}。</li>
 * <li>掉落物：出現時通知所有權追蹤({@code onEntityLoad})；出現 10 tick 後({@code ItemEntity.setDefaultPickUpDelay})玩家的包圍盒往外
 *     水平 1 格、上下 0.5 格碰到就進背包({@code Player.aiStep})，並通知 {@code onTakeItem}。掉落物直接落在正下方的地面，不會彈也不會滾；
 *     腳下的方塊被挖掉才照原版的重力往下掉(碰到水就停在那裡)。</li>
 * <li>對生物按右鍵：出手前照 {@code MultiPlayerGameModeMixin} 在 {@code interact} 開頭問規矩({@code RuleGuard.canInteract})，擋下就不送出；
 *     客戶端回傳原版 {@code Player.interactOn} 在客戶端算出的結果(例如拿剪刀點羊一律是 {@code CONSUME})，
 *     那一下 {@link #serverDelay} 個 tick 後到伺服器，執行測試給的反應。</li>
 * <li>釣竿：客戶端不預測，{@code Player.fishing} 只跟著伺服器的浮標出現與消失變({@code FishingRodItem.use} 只在伺服器端生成浮標與
 *     {@code retrieve}；客戶端由 {@code FishingHook.setOwner}、{@code onClientRemoval} 更新)。這一下 {@link #serverDelay} 個 tick 後到伺服器：
 *     沒有浮標就拋出，有就收回。浮標從眼睛的高度、往前 0.3 格出發，初速照 {@code FishingHook(Player, Level, int, int)}
 *     (方向 (−sin yaw, −tan pitch, cos yaw)，長度乘上 0.6/長度 + 0.5)，每 tick 先受重力 0.03 再移動、速度乘 0.92({@code FishingHook.tick})；
 *     進到水的那一格就停在那裡，撞到實心方塊停在前一個位置。原版初速有一點隨機({@code triangle(0.5, 0.0103365)})，這裡沒有。</li>
 * <li>咬鉤：浮標落水 {@link #biteAfter} 個 tick 後咬住 {@link #nibbleTicks} 個 tick，放掉後照同樣的間隔再來(原版的等待是隨機的，
 *     咬住 20–40 tick：{@code FishingHook.catchingFish})。咬住時收竿才有漁獲({@code retrieve} 看 {@code nibble > 0})，
 *     {@link #catchDelay} 個 tick 後進背包，或由測試指定掉在地上({@link #catchLandsAt})；釣竿不會磨損。</li>
 * </ul>
 *
 * <p>伺服器要不要接受由測試決定({@link #refuse}、{@link #refuseUsing}、{@link #ignore}、{@link #refuseUses})；別的玩家改了世界用 {@link #serverSets}。
 * 原版的 {@code ClientLevel}、{@code LocalPlayer}、{@code MultiPlayerGameMode} 與 {@code Minecraft} 沒有連線建不出來，這裡略過建構式配置出實例。
 * 同一時間只能有一個：新的會取代舊的，測試結束時呼叫 {@link #release} 還原全域的 {@code Minecraft} 實例。
 */
public final class FakeClient {
	private static FakeClient active;
	private static Minecraft before;

	/** 伺服器收到一下操作到客戶端收到回送之間隔幾個 tick。 */
	public int serverDelay = 3;
	/** 伺服器撿起掉落物後，客戶端幾個 tick 才看到它消失、背包多了它(原版要等拿取的封包傳回來)；0 是同一個 tick。 */
	public int pickupDelay;
	/** 方塊更新到了之後，ack 再晚幾個 tick 到(0 是同一個 tick，原版的常態)。 */
	public int ackDelay;
	/** 送往伺服器的操作，照送出的順序：{@code t<tick> use <item> on <x, y, z> <face>}。 */
	public final List<String> sent = new ArrayList<>();
	/** 玩家挨的每一下：{@code t<tick> <生物> hits <傷害>}。 */
	public final List<String> hits = new ArrayList<>();
	/** 玩家橫掃打到的每一隻(不是打的那隻)：{@code t<tick> <生物>}，見 {@code FakeEntities.attack}。 */
	public final List<String> swept = new ArrayList<>();
	/** 浮標落水後幾個 tick 咬鉤；負數是一直不咬。 */
	public int biteAfter = -1;
	/** 咬住幾個 tick 後放掉(原版 20–40 隨機，取最短的)。 */
	public int nibbleTicks = 20;
	/** 咬住時收竿，漁獲幾個 tick 後進背包。量測 fish_reachable_shore 20 次：48 尾都是 9 tick。 */
	public int catchDelay = 9;
	/** 咬住時收竿，漁獲沒飛回來、掉在這一格(被岸邊擋住、停在水邊；原版的漁獲是朝玩家拋出的掉落物)；null 是照 {@link #catchDelay} 飛進背包。 */
	public BlockPos catchLandsAt;
	/** 釣上來的東西。 */
	public Item catches = Items.COD;
	/** 導航收到目標後每走一格要幾個 tick，玩家每個 tick 沿路線前進；負數是走不到(除非用 {@link #walkArrives} 指定)。原版走路每 tick 約 0.216 格。 */
	public int ticksPerBlock = -1;
	/** 導航找不到路：收到目標的下一個 tick 就停下來，玩家不動。沒設這個也沒設走法時，導航一直在走卻到不了(中途卡住)。 */
	public boolean noPath;
	/** {@link #noPath} 時導航交代的原因(正式導航的 {@code NavOutcome})；null 是停下來不交代原因。 */
	public blockagent.core.nav.NavOutcome.Reason noPathBecause;
	public final Minecraft mc;
	public final ClientLevel level;
	public final LocalPlayer player;
	final TaskHarness harness;
	public final FakeWorld world;
	final Inventory inventory;
	final FakeBlocks blocks = new FakeBlocks(this);
	final FakeEntities entities = new FakeEntities(this);
	final FakeFishing fishing = new FakeFishing(this);
	final FakeChests chests = new FakeChests(this);
	final FakeWriting writing = new FakeWriting(this);
	final FakeWalking walking = new FakeWalking(this);
	final FakeRoutes routes = new FakeRoutes(this);
	final FakeShooting shooting = new FakeShooting(this);
	final FakeHealth health = new FakeHealth(this);
	private final List<Runnable> scripts = new ArrayList<>();
	/** 上一個 tick 主手拿的東西。 */
	private ItemStack wielded = ItemStack.EMPTY;

	/** 伺服器不接受容器裡的點擊：每一下到了伺服器都不套用，整包重送畫面的內容(客戶端的預測被改回去)。 */
	public boolean bounceClicks;

	/** 伺服器不准用桶子(例如領地不准)：裝水、倒水都不改伺服器的世界，照樣回送點擊格與落點兩格和 ack。 */
	public boolean refuseBuckets;
	/** 伺服器只不准倒水(裝水照常)：倒水不改伺服器的世界，照樣回送兩格和 ack。 */
	public boolean refusePours;

	public FakeClient(TaskHarness harness) {
		this.harness = harness;
		world = blank(FakeWorld.class);
		world.blocks = blocks.client;
		world.chunks = blank(FakeWorld.Chunks.class);
		world.chunks.world = world;
		world.entities = new ArrayList<>();
		world.blockEntities = new HashMap<>();
		world.dice = net.minecraft.util.RandomSource.create(0);
		// 世界資料(難度普通、非極限、非超平坦)：生成怪物與算傷害時原版會問難度
		var data = new ClientLevel.ClientLevelData(net.minecraft.world.Difficulty.NORMAL, false, false);
		set(ClientLevel.class, world, "clientLevelData", data);
		set(Level.class, world, "levelData", data);
		// 原版資料載入的註冊表(附魔這類資料驅動的也有)，客戶端與伺服器的世界同一套
		set(Level.class, world, "registryAccess", blockagent.Vanilla.registries());
		set(Level.class, blocks.serverLevel, "registryAccess", blockagent.Vanilla.registries());
		// 世界邊界用原版預設(邊長六千萬格)：原版的碰撞會問玩家是不是貼著邊界
		set(ClientLevel.class, world, "worldBorder", new net.minecraft.world.level.border.WorldBorder());
		// 沒有維度與生態域的環境屬性：每一項都是預設值(主世界的值，例如水不會蒸發)
		set(ClientLevel.class, world, "environmentAttributes", net.minecraft.world.attribute.EnvironmentAttributeSystem.builder().build());
		FakePlayer body = blank(FakePlayer.class);
		body.world = world;
		// 主手那一格讀的是背包選中的格子(原版玩家用的就是這個類別)
		EntityEquipment equipment = new net.minecraft.world.entity.player.PlayerEquipment(body);
		set(LivingEntity.class, body, "equipment", equipment);
		inventory = new Inventory(body, equipment);
		body.items = inventory;
		body.owner = this;
		body.health = 20;
		body.mainSupportingBlockPos = java.util.Optional.empty();
		set(Player.class, body, "inventory", inventory);
		set(LivingEntity.class, body, "activeEffects", new HashMap<>());
		set(Player.class, body, "abilities", new net.minecraft.world.entity.player.Abilities());
		set(LivingEntity.class, body, "attributes", new AttributeMap(Player.createAttributes().build()));
		set(Entity.class, body, "eyeHeight", 1.62f);
		set(Entity.class, body, "onGround", true);
		entities.number(body);
		// 其餘還空著的欄位(同步資料、亂數、流體狀態、冷卻…)借一個走原版建構式的玩家的：玩家各層類別的欄位定義與 LocalPlayer 相同
		var twin = new net.minecraft.client.player.RemotePlayer(world, new com.mojang.authlib.GameProfile(java.util.UUID.randomUUID(), "test"));
		set(net.minecraft.network.syncher.SynchedEntityData.class, twin.getEntityData(), "entity", body);
		for (Class<?> layer = Player.class; layer != Object.class; layer = layer.getSuperclass()) Blank.borrow(layer, twin, body);
		var menu = new net.minecraft.world.inventory.InventoryMenu(inventory, true, body);
		set(Player.class, body, "inventoryMenu", menu);
		body.containerMenu = menu;
		FakePlayer.Clicks clicks = blank(FakePlayer.Clicks.class);
		clicks.owner = this;
		FakePlayer.Net net = blank(FakePlayer.Net.class);
		net.owner = this;
		set(LocalPlayer.class, body, "connection", net);
		set(MultiPlayerGameMode.class, clicks, "connection", net);
		// 伺服器送來的配方資料：屬性集是空的(熔爐畫面 Shift 點背包的東西不會進原料格)，沒有切石機配方
		set(ClientPacketListener.class, net, "recipes", new ClientRecipeContainer(java.util.Map.of(), SelectableRecipe.SingleInputSet.empty()));
		set(ClientLevel.class, world, "connection", net);
		mc = blank(Minecraft.class);
		set(MultiPlayerGameMode.class, clicks, "minecraft", mc);
		set(Minecraft.class, mc, "font", FakeFont.create());
		set(Minecraft.class, mc, "gui", blank(FakePlayer.Screens.class));
		// 輸入法管理：沒開過輸入就不碰視窗(原版 stopTextInput 只在畫面是開著輸入的那一個時才動)
		set(Minecraft.class, mc, "textInputManager", blank(com.mojang.blaze3d.platform.TextInputManager.class));
		// 真的原版按鍵物件：正式的 Body 照常按，FakeWalking 每個 tick 讀它們移動玩家
		var options = blank(Options.class);
		String[] names = {"keyUp", "keyLeft", "keyDown", "keyRight", "keyJump", "keyShift", "keySprint", "keyUse", "keyAttack"};
		for (int i = 0; i < names.length; i++) {
			set(Options.class, options, names[i],
				new KeyMapping("test." + names[i], 320 + i, KeyMapping.Category.MOVEMENT));
		}
		// 潛行與衝刺是按住模式(原版預設)
		for (String toggle : new String[]{"toggleCrouch", "toggleSprint"}) {
			set(Options.class, options, toggle, OptionInstance.createBoolean("test." + toggle, false));
		}
		set(Minecraft.class, mc, "options", options);
		mc.level = world;
		mc.player = body;
		mc.gameMode = clicks;
		level = world;
		player = body;
		seed(0);
		standAt(0.5, 64, 0.5);
		// 站著不動時的速度：每 tick 被重力往下拉一點、又被地面擋住(原版 (0 − 0.08) × 0.98)
		body.setDeltaMovement(0, -0.0784, 0);
		if (active == null) before = (Minecraft) get(Minecraft.class, null, "instance");
		active = this;
		set(Minecraft.class, null, "instance", mc);
		harness.client = mc;
		harness.beforeTick = this::beforeTick;
	}

	/** 還原全域的 {@code Minecraft} 實例；用到 {@link FakeClient} 的測試在每個案例結束後呼叫。 */
	public static void release() {
		if (active == null) return;
		set(Minecraft.class, null, "instance", before);
		active = null;
		before = null;
	}
	// ---- 佈置 ----

	/**
	 * 這是單人世界(整合伺服器)，遊戲規則 keepInventory 照 {@code keep}：客戶端讀得到的只有 {@code mc.getSingleplayerServer()} 的
	 * {@code getGameRules()}(javap 26.3：{@code ServerLevel.getGameRules} 讀的也是它)。伺服器本身不運作，只帶這一條規則；
	 * 沒呼叫時沒有整合伺服器，跟連到別人的伺服器一樣讀不到規則。
	 */
	public void keepInventory(boolean keep) {
		var rules = new net.minecraft.world.level.gamerules.GameRules(List.of(net.minecraft.world.level.gamerules.GameRules.KEEP_INVENTORY));
		rules.set(net.minecraft.world.level.gamerules.GameRules.KEEP_INVENTORY, keep, null);
		var server = blank(net.minecraft.client.server.IntegratedServer.class);
		set(net.minecraft.server.MinecraftServer.class, server, "gameRules", rules);
		set(Minecraft.class, mc, "singleplayerServer", server);
	}

	/** 開場的地形：客戶端與伺服器都有。 */
	public void block(BlockPos pos, Block block) {
		blocks.block(pos, block);
	}

	/** 開場的地形，指定方塊狀態(朝向、半磚上下等)。 */
	public void block(BlockPos pos, BlockState state) {
		blocks.block(pos, state);
	}

	/** 一片平地：{@code y} 那一層從 (x1, z1) 到 (x2, z2)。 */
	public void floor(int x1, int z1, int x2, int z2, int y, Block block) {
		for (BlockPos p : BlockPos.betweenClosed(x1, y, z1, x2, y, z2)) block(p, block);
	}

	/** 玩家站的位置(腳底)。 */
	public void standAt(double x, double y, double z) {
		set(Entity.class, player, "position", new Vec3(x, y, z));
		set(Entity.class, player, "blockPosition", BlockPos.containing(x, y, z));
		// 照原版 Entity.setPosRaw：移動後清掉快取的 inBlockState，避免 onClimbable 等呼叫讀到舊格
		set(Entity.class, player, "inBlockState", null);
		set(Entity.class, player, "bb", new AABB(x - 0.3, y, z - 0.3, x + 0.3, y + 1.8, z + 0.3));
	}

	/** 背包第 {@code slot} 格(0–8 是快捷列)變成這樣；開場佈置與伺服器同步背包都用它。 */
	public void give(int slot, Item item, int count) {
		give(slot, new ItemStack(item, count));
	}

	/** 背包第 {@code slot} 格放這一疊(帶耐久、附魔這類元件的東西)。 */
	public void give(int slot, ItemStack stack) {
		inventory.setItem(slot, stack);
		chests.gave(slot);
	}

	/** 伺服器同步背包：多了這些東西(先疊到同種的那一格，疊不下放進第一個空格)。 */
	public void receive(Item item, int count) {
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack at = inventory.getItem(i);
			if (at.is(item) && at.getCount() + count <= at.getMaxStackSize()) {
				at.grow(count);
				chests.gave(i);
				return;
			}
		}
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			if (inventory.getItem(i).isEmpty()) {
				give(i, new ItemStack(item, count));
				return;
			}
		}
	}

	/** 導航每次收到目標，{@code ticks} 個 tick 後玩家就站到這個位置(腳底)、導航停下；沒設定就一直走不到。 */
	public void walkArrives(int ticks, double x, double y, double z) {
		walking.walkArrives(ticks, x, y, z);
	}

	/** 取消 {@link #walkArrives}：之後照 {@link #ticksPerBlock} 沿路線走。 */
	public void walkAlongRoute() {
		walking.walkAlongRoute();
	}

	/** 浮標現在在哪一格；沒有浮標回 null。 */
	public BlockPos bobber() {
		return fishing.bobber();
	}

	public int count(Item item) {
		int n = 0;
		for (int i = 0; i < inventory.getContainerSize(); i++) {
			if (inventory.getItem(i).is(item)) n += inventory.getItem(i).getCount();
		}
		return n;
	}

	// ---- 伺服器 ----

	/** 伺服器那份背包裡有幾個這種東西(容器點擊沒照客戶端的預測時，兩邊會不同；見 {@link FakeChests})。 */
	public int serverCount(Item item) {
		return chests.serverCount(item);
	}

	/** 伺服器拒絕之後點在這一格上的操作：自己的世界不改，照樣回送那兩格與 ack。 */
	public void refuse(BlockPos clicked) {
		blocks.refuse(clicked);
	}

	/** 撤銷 {@link #refuse}：伺服器之後處理到的、點在這一格上的操作照常接受(只拒絕其中一下時用)。 */
	public void allow(BlockPos clicked) {
		blocks.allow(clicked);
	}

	/** 伺服器自己關掉開著的畫面並通知客戶端(例如別的外掛或指令關的)，這個 tick 生效。 */
	public void serverClosesScreen() {
		chests.serverCloses();
	}

	/**
	 * 客戶端沒載入這一格所在的區塊(人走遠了，伺服器沒送或已經卸載)：客戶端讀到 {@code VOID_AIR}、{@code isLoaded} 是 false；
	 * 伺服器的世界不變。見 {@code FakeWorld.unloaded}。
	 */
	public void unload(BlockPos inChunk) {
		if (world.unloaded == null) world.unloaded = new java.util.HashSet<>();
		world.unloaded.add(net.minecraft.world.level.ChunkPos.pack(inChunk));
	}

	/** 伺服器對點在這一格上的操作什麼都不回，也沒有 ack(伺服器卡住)。 */
	public void ignore(BlockPos clicked) {
		blocks.ignore(clicked);
	}

	/**
	 * 挖這一格時伺服器落後(客戶端走的 tick 比伺服器多)：停手那一下到伺服器時，伺服器自己數的挖掘進度還不到 0.7，
	 * 照原版不拒絕也不挖，照樣送 ack，{@code ticks} 個 tick 後才在自己的 tick 裡挖掉、回送那一格(javap 26.3
	 * {@code ServerPlayerGameMode.handleBlockBreakAction} 的 STOP_DESTROY_BLOCK 記下 {@code hasDelayedDestroy}、{@code tick} 再挖)。
	 * 客戶端在 ack 時把預測結算回原本的方塊，晚一點才收到空氣。
	 */
	public void delaysDestroy(BlockPos clicked, int ticks) {
		blocks.delaysDestroy(clicked, ticks);
	}

	/**
	 * 伺服器拒絕之後拿著這種東西對方塊按的右鍵(例如只准鋤地、不准播種的插件)：自己的世界不改，照樣回送那兩格與 ack，
	 * 同遊戲情境用伺服器端 {@code UseBlockCallback} 回 {@code FAIL}。
	 */
	public void refuseUsing(java.util.function.Predicate<ItemStack> held) {
		blocks.refuseUsing(held);
	}

	/** 別的玩家或世界自己改了這一格：伺服器的世界立刻改變，更新在這個 tick 到客戶端。 */
	public void serverSets(BlockPos pos, BlockState state) {
		blocks.serverSets(pos, state);
	}

	public BlockState clientBlock(BlockPos pos) {
		return blocks.clientBlock(pos);
	}

	public BlockState serverBlock(BlockPos pos) {
		return blocks.serverBlock(pos);
	}

	/** 伺服器挖掉這種方塊時掉什麼；沒設定的掉方塊自己的物品。 */
	public void drops(Block block, Item item, int count) {
		blocks.drops(block, item, count);
	}

	/** 在這一格放一個箱子，回傳它的 27 格內容(伺服器那份)。對它按右鍵，伺服器收到時開畫面；{@link #refuse} 的箱子打不開。 */
	public net.minecraft.world.SimpleContainer chest(BlockPos pos) {
		return chests.chest(pos);
	}

	/**
	 * 一座熔爐：原料、燃料、產物三格({@code AbstractFurnaceBlockEntity} 的 0、1、2 格)，與畫面同步的四個值
	 * (剩餘燃燒時間、這份燃料的總燃燒時間、燒了多久、要燒多久；{@code AbstractFurnaceBlockEntity.dataAccess})。
	 */
	public record Furnace(net.minecraft.world.SimpleContainer slots, net.minecraft.world.inventory.SimpleContainerData data) {}

	/** 在這一格放一張工作台(合成格的產物照 {@link #knows} 給的配方算)。 */
	public void craftingTable(BlockPos pos) {
		chests.craftingTable(pos);
	}

	/** 在這一格放一座砂輪(原版 {@code GrindstoneMenu} 的產物客戶端自己算)。 */
	public void grindstone(BlockPos pos) {
		chests.station(pos, Blocks.GRINDSTONE, (id, items) -> new net.minecraft.world.inventory.GrindstoneMenu(id, items), 0, 1);
	}

	/**
	 * 在這一格放一座附魔台(原版 {@code EnchantmentMenu})。三個選項與附魔只在伺服器做(原版的 {@code slotsChanged} 與 {@code clickMenuButton}
	 * 透過位置存取，只在伺服器端執行)：點擊或按鈕到了伺服器，照伺服器世界的這一格(周圍的書櫃)跑原版的程式，結果同一刻到客戶端。
	 * 選項由玩家的附魔種子決定(見 {@link #enchantmentSeed})。關畫面時物品與青金石退回背包。
	 */
	public void enchantingTable(BlockPos pos) {
		chests.station(pos, Blocks.ENCHANTING_TABLE, (id, items) -> new net.minecraft.world.inventory.EnchantmentMenu(id, items, chests.access(pos)), 0, 1);
	}

	/** 玩家的附魔種子(原版每次附魔後重抽)：同一個種子、同樣的物品與書櫃，三個選項每次都一樣。 */
	public void enchantmentSeed(int seed) {
		set(Player.class, player, "enchantmentSeed", seed);
	}

	/**
	 * 在這一格放一塊告示牌(例如 {@code Blocks.OAK_SIGN} 的某個朝向)，回傳伺服器的那一份方塊實體，客戶端的世界另有一份。
	 * 空手按右鍵，伺服器照原版開編輯畫面、收到文字照原版改字，再把內容送回客戶端(見 {@link FakeWriting#openSign})。
	 */
	public net.minecraft.world.level.block.entity.SignBlockEntity sign(BlockPos pos, BlockState state) {
		return writing.sign(pos, state);
	}

	/** 在這一格放一座鐵砧(原版 {@code AnvilMenu} 的產物與花費客戶端自己算；伺服器的畫面有位置存取，取產物時照原版受損或碎掉，改的方塊送到客戶端)。 */
	public void anvil(BlockPos pos) {
		chests.station(pos, Blocks.ANVIL, (id, items) -> new net.minecraft.world.inventory.AnvilMenu(id, items, chests.access(pos)), 0, 1);
	}

	/** 伺服器認得這些合成配方(原版的 {@code ShapedRecipe}、{@code ShapelessRecipe} 物件)；沒給的配方放上合成格也不會出產物。 */
	public void knows(net.minecraft.world.item.crafting.CraftingRecipe... recipes) {
		chests.recipes.addAll(List.of(recipes));
	}

	/**
	 * 伺服器認得這些切石配方。客戶端的選項清單跟著換：進遊戲時伺服器把切石機的選項(材料與產物的顯示，不含配方本體)
	 * 送給客戶端(原版 {@code ClientboundUpdateRecipesPacket} 的 {@code stonecutterRecipes})。
	 */
	public void knows(net.minecraft.world.item.crafting.StonecutterRecipe... recipes) {
		chests.cuts.addAll(List.of(recipes));
		sendRecipes();
	}

	/** 伺服器認得這些鍛造配方(原版的 {@code SmithingTransformRecipe} 這類物件)；客戶端的鍛造格放得進什麼跟著換(見 {@link #sendRecipes})。 */
	public void knows(net.minecraft.world.item.crafting.SmithingRecipe... recipes) {
		chests.smithing.addAll(List.of(recipes));
		sendRecipes();
	}

	/**
	 * 伺服器把客戶端需要的配方資料送過來(原版 {@code ClientboundUpdateRecipesPacket})：鍛造台三格與釀造台瓶子格、藥材格各放得進什麼
	 * (屬性集 {@code SMITHING_TEMPLATE}、{@code SMITHING_BASE}、{@code SMITHING_ADDITION}、{@code BREWING_INPUTS}、{@code BREWING_REAGENTS}，
	 * 原版 {@code RecipeManager} 由配方的材料建)，與切石機的選項(材料與產物的顯示，不含配方本體)。熔爐原料的屬性集是空的。
	 */
	private void sendRecipes() {
		var smithing = chests.smithing;
		var sets = java.util.Map.of(
			net.minecraft.world.item.crafting.RecipePropertySet.SMITHING_TEMPLATE,
			net.minecraft.world.item.crafting.RecipePropertySet.create(smithing.stream().flatMap(r -> r.templateIngredient().stream()).toList()),
			net.minecraft.world.item.crafting.RecipePropertySet.SMITHING_BASE,
			net.minecraft.world.item.crafting.RecipePropertySet.create(smithing.stream().map(r -> r.baseIngredient()).toList()),
			net.minecraft.world.item.crafting.RecipePropertySet.SMITHING_ADDITION,
			net.minecraft.world.item.crafting.RecipePropertySet.create(smithing.stream().flatMap(r -> r.additionIngredient().stream()).toList()),
			net.minecraft.world.item.crafting.RecipePropertySet.BREWING_INPUTS,
			net.minecraft.world.item.crafting.RecipePropertySet.create(chests.brewing.stream().map(r -> r.getInput().ingredient()).toList()),
			net.minecraft.world.item.crafting.RecipePropertySet.BREWING_REAGENTS,
			net.minecraft.world.item.crafting.RecipePropertySet.create(chests.brewing.stream().map(r -> r.getReagent().ingredient()).toList()));
		var options = chests.cuts.stream().map(r -> new SelectableRecipe.SingleInputEntry<net.minecraft.world.item.crafting.StonecutterRecipe>(r.input(),
			new SelectableRecipe<>(r.resultDisplay(), java.util.Optional.empty()))).toList();
		set(ClientPacketListener.class, player.connection, "recipes", new ClientRecipeContainer(sets, new SelectableRecipe.SingleInputSet<>(options)));
	}

	/** 在這一格放一座鍛造台(產物照 {@link #knows} 給的鍛造配方，由伺服器算)。 */
	public void smithingTable(BlockPos pos) {
		chests.station(pos, Blocks.SMITHING_TABLE, (id, items) -> new net.minecraft.world.inventory.SmithingMenu(id, items), chests.smithingResult, 0, 1, 2);
	}

	/**
	 * 在這一格放一座書台，上面擺著這本書({@code has_book=true}，按右鍵開原版的 {@code LecternMenu}，書在它唯一的一格；翻頁沒有做)。
	 * 書是空的就是空書台({@code has_book=false})：原版 {@code LecternBlock.useWithoutItem} 這時不開畫面，這裡也不開。
	 */
	public void lectern(BlockPos pos, ItemStack book) {
		var shelf = new net.minecraft.world.SimpleContainer(book);
		if (!book.isEmpty()) {
			chests.station(pos, Blocks.LECTERN, (id, items) -> new net.minecraft.world.inventory.LecternMenu(id, shelf, new net.minecraft.world.inventory.SimpleContainerData(1)));
		}
		block(pos, Blocks.LECTERN.defaultBlockState().setValue(net.minecraft.world.level.block.LecternBlock.HAS_BOOK, !book.isEmpty()));
	}

	/** 伺服器認得這些釀造配方(原版的 {@code BrewingRecipe})；客戶端的瓶子格與藥材格放得進什麼跟著換(見 {@link #sendRecipes})。 */
	public void knows(net.minecraft.world.item.crafting.BrewingRecipe... recipes) {
		chests.brewing.addAll(List.of(recipes));
		sendRecipes();
	}

	/** 在這一格放一座釀造台，回傳它的五格內容(0–2 瓶子、3 藥材、4 燃料)；伺服器那側照原版每個 tick 釀(見 {@link FakeBrewing})。 */
	public net.minecraft.world.SimpleContainer brewingStand(BlockPos pos) {
		return chests.brewingStand(pos);
	}

	/** 在這一格放一座切石機(產物照 {@link #knows} 給的切石配方，由伺服器算)。 */
	public void stonecutter(BlockPos pos) {
		chests.station(pos, Blocks.STONECUTTER, (id, items) -> new net.minecraft.world.inventory.StonecutterMenu(id, items), chests.stonecutting, 0);
	}

	/** 在這一格放一座熔爐，回傳它的三格內容與燃燒狀態(伺服器那份；不會自己燒)。 */
	/**
	 * 玩家的隨機數換成這個種子(原版 {@code Entity.random} 是不帶種子的 {@code RandomSource.create()}；替身預設種子 0)。
	 * 伺服器照它擲的結果(例如鐵砧用完碎裂，{@code AnvilMenu.onTake} 的 12%)因此每次一樣，案例可以挑出要的結果。
	 */
	public void seed(long seed) {
		set(Entity.class, player, "random", RandomSource.create(seed));
	}

	public Furnace furnace(BlockPos pos) {
		return chests.furnace(pos);
	}

	/**
	 * 伺服器給玩家這麼多經驗，客戶端同一 tick 看到。經驗球沒有做：原版熔爐取出產物時伺服器生成經驗球({@code FurnaceResultSlot} →
	 * {@code awardUsedRecipesAndPopExperience})，飛到玩家身上才加經驗，要給多少、什麼時候給由測試決定。
	 */
	public void awardXp(int points) {
		chests.awardXp(points);
	}

	// ---- 實體 ----

	/**
	 * 伺服器在這個 tick 把浮標移除，客戶端同一 tick 清掉 {@code Player.fishing}。原版 {@code FishingHook.shouldStopFishing} 在玩家不能互動、
	 * 離浮標超過 32 格時移除浮標，這裡的替身只做了沒拿釣竿那一條(見 {@code FakeFishing.rodPutAway})，其他原因由測試用這個注入。
	 */
	public void removeBobber() {
		fishing.removeHook();
	}

	/** 地上的掉落物各在哪一格。 */
	public List<BlockPos> dropsOnGround() {
		return entities.dropsOnGround();
	}

	/** 伺服器在這一格生成掉落物：落在正下方第一個不是空氣的方塊上，客戶端同一 tick 看到。 */
	public void dropAt(ItemStack stack, BlockPos pos) {
		entities.dropAt(stack, pos);
	}

	/** 掉落物停在 {@code at}(底部中心；例如柵欄柱頂靠邊的地方)，不往下掉。 */
	public void dropAt(ItemStack stack, Vec3 at) {
		entities.dropAt(stack, at);
	}

	/** 伺服器生成一隻這種生物(走原版的建構式，狀態之後用原版的方法改)，客戶端同一 tick 看到。 */
	public <T extends Entity> T spawn(EntityType<T> type, double x, double y, double z) {
		return entities.spawn(type, x, y, z);
	}

	/** 對這隻生物按右鍵的那一下到伺服器時要發生什麼(參數是送出當下手上的東西)；沒設定就什麼都不發生。 */
	public void whenUsed(Entity target, java.util.function.Consumer<ItemStack> effect) {
		entities.whenUsed(target, effect);
	}

	/** 伺服器不處理對這隻生物按右鍵(例如領地插件擋下)：拴繩不牽也不解、{@link #whenUsed} 的反應不發生；客戶端照樣算自己的結果。 */
	public void refuseUses(Entity target) {
		entities.refuseUses(target);
	}

	/** 打這隻生物的那一下到伺服器時要發生什麼(參數是送出當下手上的東西)；沒設定就什麼都不發生。 */
	public void whenAttacked(Entity target, java.util.function.Consumer<ItemStack> effect) {
		entities.whenAttacked(target, effect);
	}

	/**
	 * 伺服器廣播這隻動物冒出發情的愛心({@code EntityEvent.IN_LOVE_HEARTS}，原版 {@code Animal.setInLove} 之後 {@code broadcastEntityEvent})，
	 * 客戶端同一 tick 收到。動物的求偶、配對與生出幼崽沒有做，要發生什麼由測試在 {@link #whenUsed} 裡決定。
	 */
	public void loveHearts(Entity animal) {
		harness.runner.events().loveHearts(animal);
	}

	/** 每個 tick 伺服器處理完玩家的操作之後要做的事(例如照劇本移動生物)。 */
	public void eachTick(Runnable script) {
		scripts.add(script);
	}

	/** 伺服器把這個實體(生物或掉落物)移到這裡(腳底)，客戶端同一 tick 看到。生物不會自己動，要動由測試每個 tick 來移。 */
	public void move(Entity entity, double x, double y, double z) {
		entities.move(entity, x, y, z);
	}

	/** 這隻生物追著玩家打：每 tick 走 {@code step} 格，水平 {@code reach} 格內每 {@code cooldown} tick 打一下，扣 {@code damage} 點血。打中的記在 {@link #hits}。 */
	public void chases(Entity mob, double step, double reach, float damage, int cooldown) {
		entities.chases(mob, step, reach, damage, cooldown);
	}

	/** 這隻生物被玩家手上(主手或副手)的食物吸引：10 格內就每 tick 往玩家走 {@code step} 格，走到 2.5 格內停下；跟著時食物沒了，100 tick 內不再被吸引。 */
	public void tempted(Entity mob, java.util.function.Predicate<ItemStack> food, double step) {
		entities.tempted(mob, food, step);
	}

	/** 這隻生物被玩家打中後驚慌亂跑：身邊 5 格內挑點、每 tick 跑 {@code step} 格，最後一次被打後 40 tick 內跑完一段就再挑一段。 */
	public void panics(Entity mob, double step) {
		entities.panics(mob, step);
	}

	/** 這隻生物(主手要有弓)照原版骷髏的節奏拉弓射玩家；{@code interval} 是射完到再拉弓的 tick 數(骷髏一般難度 40)。 */
	public void archer(net.minecraft.world.entity.Mob mob, int interval) {
		shooting.archer(mob, interval);
	}

	/** 伺服器移除這個實體(生物或掉落物)，客戶端同一 tick 看到。 */
	public void remove(Entity entity) {
		entities.remove(entity);
	}

	/**
	 * 主手換了東西就換掉它帶的屬性加成(武器的攻擊速度與傷害)：原版每個 tick 在 {@code LivingEntity.collectEquipmentChanges} 做這件事，
	 * 沒做的話攻擊蓄力會照空手的速度算。
	 */
	private void wield() {
		ItemStack now = inventory.getSelectedItem();
		if (ItemStack.matches(now, wielded)) return;
		var attributes = player.getAttributes();
		wielded.forEachModifier(net.minecraft.world.entity.EquipmentSlot.MAINHAND, (attribute, modifier) -> {
			var instance = attributes.getInstance(attribute);
			if (instance != null) instance.removeModifier(modifier);
		});
		now.forEachModifier(net.minecraft.world.entity.EquipmentSlot.MAINHAND, (attribute, modifier) -> {
			var instance = attributes.getInstance(attribute);
			if (instance != null) instance.addOrUpdateTransientModifier(modifier);
		});
		wielded = now.copy();
	}

	/** 每個 tick 任務之前：伺服器處理到達的操作並回送，世界往前走一步。 */
	private void beforeTick() {
		wield();
		shooting.tickPlayer();
		if (player.hurtTime > 0) player.hurtTime--;
		blocks.tick();
		chests.tick();
		writing.tick();
		Vec3 from = player.position();
		walking.tick();
		((FakePlayer) player).moved = player.position().subtract(from);
		shooting.sendPose();
		health.tick();
		fishing.tick();
		entities.tickUses();
		entities.tickLeashes();
		shooting.onServer(() -> {
			shooting.tickArrows();
			shooting.tickArchers();
		});
		scripts.forEach(Runnable::run);
		entities.tickPushes();
		entities.tickDrops();
		// 攻擊蓄力每 tick 加一(LivingEntity.tick)
		set(LivingEntity.class, player, "attackStrengthTicker", (int) get(LivingEntity.class, player, "attackStrengthTicker") + 1);
		harness.kit.tracker.tick(mc);
	}
}
