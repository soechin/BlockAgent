package blockagent.game.tasks.build;

import blockagent.core.StuckPolicy;
import blockagent.core.body.Channel;
import blockagent.core.nav.ActionRules;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import blockagent.core.nav.PathRules;
import blockagent.core.nav.RoadLine;
import blockagent.core.nav.RoadPlanner;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.core.result.Outcome;
import blockagent.game.Fmt;
import blockagent.core.world.SpawnLight;
import blockagent.game.Inv;
import blockagent.game.nav.NavWindow;
import blockagent.game.scan.LightScan;
import blockagent.game.step.Kit;
import blockagent.game.step.PathChanges;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.WalkTo;
import blockagent.game.tasks.Task;
import blockagent.game.world.TaskPolicy;
import blockagent.game.world.WorkSite;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 開一條通往目的地的路({@code make_path})：沿這次開路的起點到目的地的直線開，不繞路({@link Goal.Road}，導航照
 * {@link blockagent.core.nav.RoadPlanner} 排：每一步往前一欄，每一欄平走、上一階或下一階，擋住的挖掉、沒地的補上)。
 * 直線上過不去(挖不動、不准動的方塊、處理不了的危險、高低差排不下台階)就停在開到的地方，回報停在哪、被什麼擋住；
 * 擋住的方塊只是身上沒有對的工具、徒手挖太慢時，以缺工具停下。
 * 地形還沒載入的部分走到再接著排。放下的方塊是路面(正式放置)；腳下是岩漿時鋪成三格寬，站上去會受傷的地板(岩漿塊)換掉。
 * 白天也暗的地方沿路插火把({@link Torches})，沒有火把照樣開，結案時回報沒照亮的範圍。被推離直線時走回線上接著開。
 *
 * <p>材料：排路當作填料夠用，導航採用前核對身上的填料，不夠就停在那一串放置之前，以缺料停下並報這一段還缺幾個；
 * 補了再用同樣的起點與目的地呼叫一次，開好的部分照走。
 */
public final class MakePathTask extends Task {
	/**
	 * 整趟期限照直線長度每格 30 秒算，至少 2 分鐘(設計取捨，未驗證)：遠大於實測的每格不到 1 秒(地獄情境 97 格 67 秒)，
	 * 只收尾真的卡住而卡住偵測沒抓到的情形；卡住另由施工類的卡住門檻(20 秒沒進展)收尾。
	 */
	private static final long TICKS_PER_BLOCK = 20L * 30;
	/**
	 * 走路時往前看幾步導航用不用手：和 {@code goto} 同一個取捨(10 步，衝刺約 2 秒內會走到)，這幾步都不挖不放手才讓給反射。
	 */
	private static final int HANDS_FREE_STEPS = 10;
	/** 每個 tick 記下導航接下來幾步的落腳格(正在走的這一步與下一步：一步走完的那個 tick 導航可能已經換到下一步)。 */
	private static final int PLANNED_LOOKAHEAD = 2;
	/** 開路的尋路規則(起點落腳處另外照人站在哪裡開關)；遊戲測試核對停下原因時照同一份重新判斷。 */
	public static final PathRules ROAD_RULES = PathRules.FREE.builds(true).fallAtMost(1);
	/** 被推離直線時走回線上的尋路規則：一般的走路導航(和 {@code goto} 同一套預設，不照直線)。 */
	private static final PathRules RETURN_RULES = PathRules.FREE;
	/**
	 * 走回線上之後連一欄都沒開成、又被推離直線，最多再走回去幾次(設計取捨：反射一次推開一兩格，走回去就接著開；
	 * 一直開不成表示線上那一處站不住或一直被推開，3 次後照走不回去結案，免得在原地來回)。
	 */
	private static final int MAX_RETURNS_WITHOUT_PROGRESS = 3;

	private final int tx;
	private final int tz;
	private final Integer ty;
	/** 呼叫時指定的起點；null 是開工時站的位置。 */
	private final BlockPos from;
	/** 這次開路實際用的起點({@link #start} 定)。 */
	private BlockPos origin;
	/** 這次開路：從 {@link #origin} 到目的地的直線。 */
	private Goal.Road road;
	/** 這條線的每一欄與斜向經過的轉角(水平位置，{@link #column})；{@link #start} 定。 */
	private final Set<Long> lineCells = new HashSet<>();
	/** 導航沿路放了、挖了什麼(回報用)；反射接手期間的不算。 */
	private final PathChanges changes = PathChanges.road(events, kit.tracker, () -> !suspended, Torches::isTorch);
	/**
	 * 走到過的導航落腳格(含出發點，依先後；3 格寬的路上腳下跨到兩側那幾格不算)。第一格是這次開始排路的地方：
	 * 起點，或給了起點而人已經站在這條線上時站的那一格({@link #start})。
	 */
	private final List<BlockPos> route = new ArrayList<>();
	/** 導航排過的每一步的落腳格(路的中線；3 格寬的路兩側那兩格不算)。 */
	private final Set<BlockPos> planned = new HashSet<>();
	/** 走到過的落腳格腳下撐得住人的地板(開路的路面)。 */
	private final Set<BlockPos> floors = new HashSet<>();
	/**
	 * 這次開路自己放下、還在的方塊。路兩側補的方塊，往下開台階時下一步要挖開(3 格寬的橋往下一階，落腳那一欄的路面高度正是前一步
	 * 補在前方的那一格)；自己放的方塊是正式方塊，尋路照規則不拆，要標成任務正要清掉的格子才挖得開。走過的地板除外。
	 */
	private final Set<BlockPos> ownPlaced = new HashSet<>();
	/**
	 * 後面的搜尋不准挖掉的格子：這條路走到過的落腳格的地板。一次搜尋只認得自己這段路上的地板，前一段走過的路面會被下一段挖穿
	 * (堡壘驗收第 3 條：往下挖的階梯挖掉了上一段剛走過的兩格路面，路斷了，goto 回程要墊腳)。只記導航排過的落腳格({@link #planned})。
	 * 這次自己放的其餘方塊標成可以清掉的格子({@link #ownPlaced})。尋路執行緒會讀，換新的一份不改舊的。
	 */
	private volatile WorkSite site = WorkSite.NONE;
	/** 最近這一段路的走路步驟(走不到時向它問原因)。 */
	private WalkTo leg;
	/** 導航走不下去了(停下又沒到)。 */
	private boolean stranded;
	private String stopNote;
	/** 正在走回線上或走到起點(尋路改用 {@link #RETURN_RULES})。 */
	private boolean returning;
	/** 走回線上之後還沒開出新的一欄的次數；開出一欄就歸零。 */
	private int returnsWithoutProgress;
	/** 上一次走回線上時路線有幾格(之後變多就是有進展)。 */
	private int routeAtReturn;
	/** 沿路插的火把。 */
	private final Torches torches = new Torches(kit);
	/** 該插火把的那一格(路線剛記下的落腳格)：走到那裡、接下來幾步不用手就停下來插；沒有是 null。 */
	private BlockPos torchDue;
	/** 該插火把而身上沒有火把、留著沒照亮的落腳格(依先後)。 */
	private final List<BlockPos> unlit = new ArrayList<>();

	/**
	 * @param from     起點；null 是開工時站的位置。給了而人不在這條線上時先走過去；人站在線上的某一欄(含斜向經過的轉角)就從那裡接著開
	 * @param distance 起點到目的地的距離(定整趟期限)
	 */
	public MakePathTask(Kit kit, BlockPos from, int tx, Integer ty, int tz, int distance) {
		super(kit, "make_path");
		this.from = from == null ? null : from.immutable();
		this.tx = tx;
		this.ty = ty;
		this.tz = tz;
		this.timeoutTicks = Math.max(20L * 120, distance * TICKS_PER_BLOCK);
	}

	@Override
	protected TaskPolicy.Builder declare() {
		// 人還站在這次開路的起點時，第一步連起點的落腳處一起補(PathRules.padsStart)；走開之後的重算、從線上半路接著開時不補
		return super.declare().stuck(StuckPolicy.Category.WORK).breaksAnything()
			.path(() -> returning ? RETURN_RULES : ROAD_RULES.padsStart(!route.isEmpty() && route.getFirst().equals(origin) && kit.nav.feet().equals(origin)))
			.site(() -> site);
	}

	@Override
	public String describe() {
		return "開路";
	}

	@Override
	public Progress hudProgress() {
		int length = length();
		return new Progress(length, length + blocksLeft(kit.nav.feet()));
	}

	@Override
	public String progress() {
		Kv kv = Kv.of().put("length", length()).put("dug", changes.dug()).put("placed", changes.placed());
		BlockPos feet = kit.nav.feet();
		kv.put("pos", Fmt.pos(feet)).put("blocks_left", blocksLeft(feet));
		// 這次實際用的起點與目的地：中斷或停下後，用同樣的 from 與 x,y,z 再呼叫一次就接著開
		if (origin != null) kv.put("from", Fmt.pos(origin));
		if (torches.placed() > 0) kv.put("torches_placed", torches.placed());
		if (!torches.missed().isEmpty()) kv.put("torch_missing", torches.missed().size());
		// 沒有火把不擋開路：該插的地方記下來，回報路上有幾處暗、從哪到哪
		if (!unlit.isEmpty()) kv.put("unlit", unlit.size()).put("unlit_from", Fmt.pos(unlit.getFirst())).put("unlit_to", Fmt.pos(unlit.getLast()));
		return kv.put("to", ty == null ? tx + ",?," + tz : tx + "," + ty + "," + tz).toString();
	}

	@Override
	protected void start(Minecraft mc) {
		origin = from != null ? from : kit.nav.feet().immutable();
		road = new Goal.Road(origin.getX(), origin.getY(), origin.getZ(), tx, ty, tz);
		RoadLine line = new RoadLine(road);
		for (int i = 0; i < line.size(); i++) {
			lineCells.add(column(line.x(i), line.z(i)));
			if (i + 1 < line.size() && line.x(i) != line.x(i + 1) && line.z(i) != line.z(i + 1)) {
				lineCells.add(column(line.x(i + 1), line.z(i)));
				lineCells.add(column(line.x(i), line.z(i + 1)));
			}
		}
		BlockPos feet = kit.nav.feet().immutable();
		if (feet.equals(origin) || onLine(feet)) startAt(mc, feet);
		events.whenSelfPlaced((pos, _) -> {
			if (!suspended && ownPlaced.add(pos.immutable())) updateSite();
		});
		events.whenSelfBroke((pos, _) -> {
			if (ownPlaced.remove(pos)) updateSite();
		});
	}

	/** 走到過的導航落腳格(含出發點，依先後)；測試用來沿路檢查。 */
	List<BlockPos> route() {
		return List.copyOf(route);
	}

	/** 走過幾格(出發點不算)。 */
	private int length() {
		return Math.max(0, route.size() - 1);
	}

	/** 離目的地還有幾格：水平方向較長的那一軸的格數；給了高度時上下差比較多就算上下差。 */
	private int blocksLeft(BlockPos p) {
		int across = Math.max(Math.abs(tx - p.getX()), Math.abs(tz - p.getZ()));
		return ty == null ? across : Math.max(across, Math.abs(ty - p.getY()));
	}

	@Override
	protected Step flow(Minecraft mc) {
		return Steps.seq(Steps.defer(this::toOrigin), Steps.defer(this::resumeTorch), Steps.loop(this::nextLeg));
	}

	/** 從 {@code feet} 開始排路：記成路線的第一格，地板記成不准挖。 */
	private void startAt(Minecraft mc, BlockPos feet) {
		route.add(feet);
		keepFloor(mc, feet);
	}

	/** 水平位置 (x, z) 的鍵。 */
	private static long column(int x, int z) {
		return (long) x << 32 | z & 0xFFFFFFFFL;
	}

	/** {@code feet} 在這條路的直線上：直線的某一欄，或斜向兩欄之間開路經過的轉角({@link RoadLine#cornerBefore})；高度不看。 */
	private boolean onLine(BlockPos feet) {
		return lineCells.contains(column(feet.getX(), feet.getZ()));
	}

	/**
	 * 給了起點而人不在這條線上：先用一般的走路導航走到起點，再沿起點到目的地的直線開(已經開好的部分排出來不挖不放，直接走過去)。
	 * 走不到就照走不到結案。人在線上時 {@link #start} 已經從站的地方開始，不走回起點。
	 */
	private Step toOrigin() {
		if (!route.isEmpty()) return null;
		WalkTo walk = WalkTo.onto(this, origin, _ -> kit.nav.feet().equals(origin), _ -> Outcome.OK);
		return Steps.seq(Steps.run(_ -> returning = true), walk, Steps.defer(() -> {
			returning = false;
			if (!kit.nav.feet().equals(origin)) {
				NavOutcome why = walk.failure();
				return Steps.result(Outcome.unmet(ErrorCode.PATH_BLOCKED, "could not walk to the start " + Fmt.pos(origin) + " ("
						+ (why == null ? "no path" : why.detail()) + "); stopped at " + Fmt.pos(kit.nav.feet()))
					.hint("give a start you can walk to (for example where the road already made ends), or leave out from to start where you stand"));
			}
			return Steps.run(m -> startAt(m, origin));
		}));
	}

	@Override
	protected String result(Minecraft mc) {
		return stopNote != null ? stopNote : Kv.of().put("arrived", true).toString();
	}

	/** 站在導航排過的新的一個落腳格上就記進路線(見 {@link #nextLeg} 裡的說明)。 */
	private void recordStand(Minecraft mc) {
		BlockPos now = kit.nav.feet();
		if (now.equals(route.getLast()) || !planned.contains(now) || !standable(mc, now)) return;
		route.add(now.immutable());
		kit.tracker.keepAsFormal(now.below());
		keepFloor(mc, now);
		markProgress();
		torchDue = null;
		if (lit(mc, now)) return;
		if (Inv.countWithOffhand(mc.player, Torches.TORCH) > 0) {
			torchDue = now.immutable();
		} else {
			unlit.add(now.immutable());
		}
	}

	/**
	 * 站的這一格不會因為亮度生怪，或插了火把也照不亮，不用插：
	 * <ul>
	 * <li>光照引擎讀到的亮度白天不會生怪({@link #alwaysDark} 是 false)；</li>
	 * <li>這條線上(直線的欄與經過的轉角)有一支火把離這一格不超過它照得夠亮的距離({@link SpawnLight#reach}，地獄 6、主世界 13；
	 * 曼哈頓距離，亮度每格減 1)。直接看火把在哪：剛插的火把客戶端的光照可能還沒算完，離線的替身沒有光照；只認線上的火把，
	 * 沿著這條路量的距離就是曼哈頓距離，不會隔著牆；</li>
	 * <li>這次因為沒火把或插不了而記下的格子離這一格不超過同一個距離(一處暗的只記一次)；</li>
	 * <li>火把照不出夠亮的格子({@code reach} 小於 0，終界)。</li>
	 * </ul>
	 * 站到暗的格子就在那一格插，不照欄數隔開：開完之後走過的每一格都夠亮，同一條路從哪一頭、再開幾次都不會再插
	 * (照欄數隔開時，起點後的那幾欄與高低差拉開的地方沒被檢查過、留著暗，反方向再開會補插)。
	 */
	private boolean lit(Minecraft mc, BlockPos feet) {
		int reach = SpawnLight.reach(Blocks.TORCH.defaultBlockState().getLightEmission(), LightScan.rules(mc.level));
		if (reach < 0 || !alwaysDark(mc, feet)) return true;
		for (BlockPos p : unlit) {
			if (p.distManhattan(feet) <= reach) return true;
		}
		for (BlockPos p : torches.missed()) {
			if (p.distManhattan(feet) <= reach) return true;
		}
		BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
		for (int dx = -reach; dx <= reach; dx++) {
			for (int dz = -reach + Math.abs(dx); dz <= reach - Math.abs(dx); dz++) {
				if (!lineCells.contains(column(feet.getX() + dx, feet.getZ() + dz))) continue;
				int dy = reach - Math.abs(dx) - Math.abs(dz);
				for (int y = -dy; y <= dy; y++) {
					if (Torches.torchAt(mc.level, at.set(feet.getX() + dx, feet.getY() + y, feet.getZ() + dz))) return true;
				}
			}
		}
		return false;
	}

	/** 腳那一格連白天都暗得會生怪(洞穴、地底、地獄)：只有夜晚才暗的地面不插，免得白天的地面路每隔幾格就一支火把。 */
	private static boolean alwaysDark(Minecraft mc, BlockPos feet) {
		int block = mc.level.getBrightness(LightLayer.BLOCK, feet), sky = mc.level.getBrightness(LightLayer.SKY, feet);
		return SpawnLight.exposure(block, sky, LightScan.rules(mc.level)) == SpawnLight.Exposure.ALWAYS;
	}

	/**
	 * 停下來插火把：人站在該插的那一格上，而且導航正在做的這一步可以中斷(不在半空、沒有等伺服器確認的挖放、這一步的路面放完了)。
	 * 不等到不用手的路段：一路都要挖的隧道裡接下來那一步一直要用手，等不到就一支都插不了，暗的格子留到反方向再開才補。
	 */
	private boolean torchStop() {
		return torchDue != null && kit.nav.feet().equals(torchDue) && kit.nav.canReroute();
	}

	/** 在該插的那一格插一支；插不了或伺服器沒收就記下來繼續開，沒火把也不擋開路。 */
	private Step placeTorch() {
		BlockPos at = torchDue;
		torchDue = null;
		Minecraft mc = Minecraft.getInstance();
		if (at == null || !kit.nav.feet().equals(at)) return null;
		if (torches.settle(mc.level, at) || torches.confirmedTorchAt(mc.level, at)) return null;
		return torchAt(mc, at);
	}

	private Step torchAt(Minecraft mc, BlockPos at) {
		return torches.place(mc.level, at, "out of torches at " + Fmt.pos(at), o -> {
			if (o.kind() == Outcome.Kind.UNMET) unlit.add(at);
			return Outcome.OK;
		});
	}

	/**
	 * 被反射打斷時剛送出一支火把、伺服器還沒回報：先接回去等那一下的回報，照回報結算(伺服器沒收就記成插不了)，再接著排路。
	 * 那一格就是人站的格子，還在等回送時導航把它當成不知道的格子，從那裡排路會以「沒載入」停下。
	 */
	private Step resumeTorch() {
		BlockPos at = torches.unconfirmed();
		if (at == null || kit.tracker.pendingPlacement(at) == null) return null;
		return torchAt(Minecraft.getInstance(), at);
	}

	/** 沿直線開到目的地(導航走不下去時回來，照原因結案)；到了或停下時回 null。 */
	private Step nextLeg() {
		if (stopNote != null || kit.nav.reached(road)) return null;
		BlockPos toward = new BlockPos(tx, ty != null ? ty : kit.nav.feet().getY(), tz);
		WalkTo walk = WalkTo.toward(this, road, toward, _ -> kit.nav.reached(road), _ -> {
			stranded = true;
			return Outcome.OK;
		}).giveUpWhen(_ -> torchStop());
		leg = walk;
		// 每走到導航排過的一個落腳格就記下來，算進度(跨台階途中經過的其他格不算；往下一階時下一步可能在人落地前就開始，不等落地)；
		// 腳下是自家的尋路墊腳就改記成正式路面
		// (之後的導航不會把它當墊腳拆掉)，地板也記成後面的搜尋不准挖。3 格寬的路上腳下那格常跨到兩側，那兩格不算：它們不是路的中線，
		// 兩側的方塊又是往下開台階時要挖開的
		Step track = m -> {
			planned.addAll(kit.nav.routeAhead(PLANNED_LOOKAHEAD));
			recordStand(m);
			return Outcome.PENDING;
		};
		Step watched = Steps.using(() -> kit.nav.handsFree(HANDS_FREE_STEPS) ? Channel.WALKING : Channel.ALL, Steps.during(walk, track));
		// 走到目的地的那個 tick 導航就收工，沿路記錄沒機會記到最後那一格，走完再記一次
		// 停下來插火把時這一段沒走完：插完回到迴圈，從站的地方接著排(已經開好的部分不挖不放)
		return Steps.seq(Steps.run(_ -> stranded = false), watched, Steps.run(this::recordStand), Steps.defer(this::afterLeg), Steps.defer(this::placeTorch));
	}

	/** 人站穩在 {@code feet} 這一格：站在地上，而且照尋路的站位定義({@link ActionRules#standSurfaceY})這一格站得住。 */
	/** 腳在 {@code feet} 時的地板記成不准挖；腳下不是撐得住人的方塊(水、梯子那一格)不記，之後還能在那裡鋪。 */
	private void keepFloor(Minecraft mc, BlockPos feet) {
		BlockPos floor = feet.below().immutable();
		if (!NavWindow.liveGrid(mc.level).cell(floor.getX(), floor.getY(), floor.getZ()).solidSupport()) return;
		if (floors.add(floor)) updateSite();
	}

	private void updateSite() {
		Set<BlockPos> clearing = new HashSet<>(ownPlaced);
		clearing.removeAll(floors);
		site = new WorkSite(floors, "floor of the path this make_path already made", clearing, Set.of(), Set.of(), Set.of(), floors);
	}

	/** 腳在 {@code feet} 這一格站得住(落腳面在；往下一階時人還在落，不等落地)。 */
	private static boolean standable(Minecraft mc, BlockPos feet) {
		return !Double.isNaN(ActionRules.standSurfaceY(NavWindow.liveGrid(mc.level), feet.getX(), feet.getY(), feet.getZ()));
	}

	/** 導航停下又沒到：照它交代的原因結案。 */
	private Step afterLeg() {
		if (!stranded) return null;
		NavOutcome why = leg == null ? null : leg.failure();
		NavOutcome.Reason reason = why == null ? NavOutcome.Reason.NO_PATH : why.reason();
		String where = "stopped at " + Fmt.pos(kit.nav.feet());
		if (reason == NavOutcome.Reason.NO_PATH && why != null && why.detail().startsWith(RoadPlanner.OFF_LINE)) return backToLine(why.detail());
		BlockPos feet = kit.nav.feet();
		if (reason == NavOutcome.Reason.NO_PATH && why != null && why.detail().startsWith(RoadPlanner.TOO_STEEP) && ty != null
			&& Math.abs(ty - feet.getY()) > Math.max(Math.abs(tx - feet.getX()), Math.abs(tz - feet.getZ()))) {
			return Steps.result(tooSteep(feet, why.detail()));
		}
		if (reason == NavOutcome.Reason.NO_PATH && why != null && RoadPlanner.stoppedForWantOfTool(why.detail())) {
			return Steps.result(Outcome.unmet(ErrorCode.MISSING_TOOL,
					"no tool for the block in the way, and digging it by hand is too slow: " + RoadPlanner.stopReason(why.detail()) + "; " + where)
				.hint("craft or equip a tool for that block (a pickaxe for stone, deepslate and ores) and call make_path again with the same from "
					+ "and x,y,z (both in this report); the part already made is kept"));
		}
		if (reason == NavOutcome.Reason.NO_PATH && why != null && RoadPlanner.stoppedToKeepPassage(why.detail())) {
			return Steps.result(Outcome.unmet(ErrorCode.PATH_BLOCKED,
					"the straight line crosses an existing tunnel or cave here, and the ways forward left would block that passage "
						+ "(make_path does not cut off places that were walkable; the [walkable spots cut apart] part names two spots, by where "
						+ "the feet stand, that can walk to each other now and could not after the block changes it lists): "
						+ RoadPlanner.stopReason(why.detail()) + "; " + where)
				.hint("walk through the existing passage (goto), or pick a destination whose straight line meets the passage at its "
					+ "floor height or passes well above or below it; the part already made is kept"));
		}
		if (reason == NavOutcome.Reason.NO_PATH && why != null && RoadPlanner.isStop(why.detail())) {
			return Steps.result(Outcome.unmet(ErrorCode.PATH_BLOCKED,
					"the straight line is blocked: " + RoadPlanner.stopReason(why.detail()) + "; " + where)
				.hint("make_path goes straight and does not detour: pick a destination whose straight line avoids the obstacle, or clear it"));
		}
		if (why != null && reason == NavOutcome.Reason.EXECUTION_BLOCKED && why.failedMove() != null) {
			return Steps.result(Outcome.unmet(ErrorCode.PATH_BLOCKED,
					"a step of the road could not be carried out (" + why.failedMove() + " to " + why.failedX() + "," + why.failedY() + "," + why.failedZ()
						+ "): " + why.detail() + "; " + where)
				.hint("look at the named cell; call make_path again with the same from and x,y,z (both in this report) to plan again from here"));
		}
		return switch (reason) {
			case MISSING_MATERIALS -> Steps.result(Outcome.unmet(ErrorCode.MISSING_MATERIALS,
					"not enough fill blocks for the stretch ahead (counted for the next stretch planned, not the whole way): "
						+ why.detail() + "; " + where)
				.hint("bring several stacks of netherrack, dirt or cobblestone (a long road needs much more than this stretch) and call "
					+ "make_path again with the same from and x,y,z (both in this report); the part already made is kept"));
			case UNLOADED_CHUNK -> {
				stopNote = Kv.of().put("arrived", false).put("stopped", "unloaded").toString();
				yield null;
			}
			default -> Steps.result(Outcome.unmet(ErrorCode.PATH_BLOCKED,
					"the road stopped (" + reason.name().toLowerCase(Locale.ROOT) + "): " + (why == null ? "no path" : why.detail()) + "; " + where)
				.hint("call make_path again with the same from and x,y,z (both in this report) to plan again from here"));
		};
	}

	/**
	 * 人不在直線上、也不在線的鄰格(反射躲岩漿、自衛被擊退推開)：用一般的走路導航走回這條路開好的最後一欄
	 * (路線的最後一格；還沒開時是起點)，再接著排。走不回去，或走回去之後連一欄都沒開成又被推開超過
	 * {@link #MAX_RETURNS_WITHOUT_PROGRESS} 次，照離開路線、走不回去結案。
	 */
	private Step backToLine(String detail) {
		if (route.size() > routeAtReturn) returnsWithoutProgress = 0;
		routeAtReturn = route.size();
		BlockPos back = route.getLast();
		String where = "at " + Fmt.pos(kit.nav.feet()) + ", the last built point of the road is " + Fmt.pos(back);
		if (++returnsWithoutProgress > MAX_RETURNS_WITHOUT_PROGRESS) {
			return Steps.result(offLine("kept being pushed off the road line: " + detail + "; " + where));
		}
		WalkTo walk = WalkTo.onto(this, back, _ -> kit.nav.feet().equals(back), _ -> Outcome.OK);
		return Steps.seq(Steps.run(_ -> returning = true), walk, Steps.defer(() -> {
			returning = false;
			if (kit.nav.feet().equals(back)) return null;
			NavOutcome why = walk.failure();
			return Steps.result(offLine("left the road line and could not walk back to it (" + (why == null ? "no path" : why.detail()) + "); " + where));
		}));
	}

	/**
	 * 太陡：路每往前一欄最多上下一格，目的地的高度差比剩下的水平距離大時排不下台階(不在原地挖往下或疊往上的階梯)。
	 * 回報水平至少要離目的地幾格(等於高度差)，讓呼叫的一方換一個夠遠的起點或目的地。
	 */
	private Outcome tooSteep(BlockPos feet, String detail) {
		int rise = Math.abs(ty - feet.getY());
		int across = Math.max(Math.abs(tx - feet.getX()), Math.abs(tz - feet.getZ()));
		String dir = ty > feet.getY() ? "higher" : "lower";
		return Outcome.unmet(ErrorCode.PATH_BLOCKED,
				"too steep: the destination is " + rise + " blocks " + dir + " but only " + across + " blocks away horizontally, and the road "
					+ "rises or drops at most 1 block per block forward, so it must start at least " + rise + " blocks away horizontally ("
					+ RoadPlanner.stopReason(detail) + "); stopped at " + Fmt.pos(feet))
			.hint("start or aim at least " + rise + " blocks away horizontally from the destination (for example a destination farther along "
				+ "the same direction, then a second make_path back), or leave out y");
	}

	/** 離開了路線、走不回去。 */
	private static Outcome offLine(String message) {
		return Outcome.unmet(ErrorCode.PATH_BLOCKED, message)
			.hint("call make_path again with the same from and x,y,z (both in this report): it goes on from where you stand if that is on the road line, "
				+ "otherwise it walks to the start first, and goes on along the road already made");
	}
}
