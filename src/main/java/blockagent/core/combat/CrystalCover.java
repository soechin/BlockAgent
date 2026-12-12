package blockagent.core.combat;


import blockagent.core.world.Hazards;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 近戰打終界水晶前挑站位與擋塊(docs/SPEC.md §2.5)：水晶一打就以威力 {@link Hazards#CRYSTAL_POWER} 爆炸，爆炸中心在水晶底部。
 * 在手搆得到水晶的站位裡，照難度、護甲、保護附魔算這一炸會掉多少血(露出比例照 {@link Hazards#seenPercent})，
 * 可以時在站位和水晶之間放一格方塊擋掉部分射線；只挑挨完這一下血還留在停手線以上、也不會被推下柱子的做法。
 * <p>
 * 純邏輯，不碰 Minecraft 類別：站位候選、放不放得上去、看不看得到、照護甲算的扣血由呼叫端用 {@link Probe} 提供。
 */
public final class CrystalCover {
	private CrystalCover() {
	}

	/**
	 * 站位每離玩家現在的位置 1 格，分數加這麼多(單位同扣血)。設計取捨：柱頂走動要繞開水晶底下的火和柱緣，
	 * 為了少扣不到半點血不值得多走一格；差幾點血時還是會走過去。這個換算比例沒有對照過實際的走動風險。
	 */
	public static final double STEP_COST = 0.5;

	/** 方塊格座標；站位是腳那一格。 */
	public record Cell(int x, int y, int z) {
		double distTo(Cell o) {
			double dx = x - o.x, dy = y - o.y, dz = z - o.z;
			return Math.sqrt(dx * dx + dy * dy + dz * dz);
		}
	}

	/** 一種做法：站在 stance，在 cover 放一格方塊(null 表示不放)，挨這一炸的結果。 */
	public record Option(Cell stance, Cell cover, Hazards.Blast blast) {
		public double taken() {
			return blast.taken();
		}
	}

	/**
	 * 挑選結果：best 是可以出手的做法(沒有是 null)；leastTaken 是所有打得到的做法裡掉血最少的
	 * (沒有可以出手的做法時拿來說明原因；連打得到的位置都沒有是 null)。
	 */
	public record Pick(Option best, Option leastTaken) {
	}

	/** 呼叫端讀世界的部分。 */
	public interface Probe {
		/** 站在 stance、cover 放了一格方塊(null 表示照現況)時，手搆得到也看得到水晶；cover 不是 null 時還要放得上去。 */
		boolean usable(Cell stance, Cell cover);

		/** 同樣情況下挨這一炸：照難度、護甲、保護附魔算完會掉多少血，會不會被推進危險。 */
		Hazards.Blast blast(Cell stance, Cell cover);
	}

	/** 挨完這一下血還在停手線以上(血量含吸收的黃心)。 */
	public static boolean survives(double hp, double stopHp, double taken) {
		return hp - taken > stopHp;
	}

	/** 可以打：挨完還在停手線以上，也不會被推進危險。 */
	public static boolean safe(double hp, double stopHp, Hazards.Blast blast) {
		return survives(hp, stopHp, blast.taken()) && !blast.pushedIntoDanger();
	}

	/**
	 * 擋塊候選：站位那一直行和水晶那一直行之間的水平矩形(兩端的行列都算)裡，腳那層和頭那層的格子，
	 * 不含站位和水晶那兩直行本身。一格方塊只擋得住穿過它的射線，矩形外的格子擋不到。
	 */
	public static List<Cell> coverCells(Cell stance, int crystalX, int crystalZ) {
		List<Cell> out = new ArrayList<>();
		int x0 = Math.min(stance.x(), crystalX), x1 = Math.max(stance.x(), crystalX);
		int z0 = Math.min(stance.z(), crystalZ), z1 = Math.max(stance.z(), crystalZ);
		for (int dy = 0; dy <= 1; dy++) {
			for (int x = x0; x <= x1; x++) {
				for (int z = z0; z <= z1; z++) {
					if (x == stance.x() && z == stance.z() || x == crystalX && z == crystalZ) continue;
					out.add(new Cell(x, stance.y() + dy, z));
				}
			}
		}
		return out;
	}

	/**
	 * 從離 from 近的站位開始試：每個站位先算不放方塊，有方塊(haveBlocks)時再算每一個擋塊候選；
	 * {@link #safe} 的做法裡，取「掉血 + 走過去的格數 × {@link #STEP_COST}」最小的，同分取先算到的(不放方塊優先)。
	 * 站位已經遠到光走路的分數就比目前最好的高時不再往下算。
	 */
	public static Pick pick(List<Cell> stances, Cell from, int crystalX, int crystalZ, boolean haveBlocks, double hp, double stopHp,
		Probe probe) {
		List<Cell> ordered = new ArrayList<>(stances);
		ordered.sort(Comparator.comparingDouble(s -> s.distTo(from)));
		Option best = null, least = null;
		double bestScore = Double.POSITIVE_INFINITY;
		for (Cell stance : ordered) {
			double walk = STEP_COST * stance.distTo(from);
			if (best != null && walk >= bestScore) break;
			List<Cell> covers = new ArrayList<>();
			covers.add(null);
			if (haveBlocks) covers.addAll(coverCells(stance, crystalX, crystalZ));
			for (Cell cover : covers) {
				if (!probe.usable(stance, cover)) continue;
				Option o = new Option(stance, cover, probe.blast(stance, cover));
				if (least == null || o.taken() < least.taken()) least = o;
				if (!safe(hp, stopHp, o.blast())) continue;
				double score = o.taken() + walk;
				if (score < bestScore) {
					bestScore = score;
					best = o;
				}
			}
		}
		return new Pick(best, least);
	}

	/** 點到軸對齊盒子的最短距離(在盒子裡是 0)；眼睛到水晶碰撞箱，同 Player.isWithinEntityInteractionRange 的量法。 */
	public static double pointToBox(double x, double y, double z, DragonPolicy.Box box) {
		double dx = Math.max(0, Math.max(box.minX() - x, x - box.maxX()));
		double dy = Math.max(0, Math.max(box.minY() - y, y - box.maxY()));
		double dz = Math.max(0, Math.max(box.minZ() - z, z - box.maxZ()));
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}
}
