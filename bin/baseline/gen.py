#!/usr/bin/env python3
"""產生基準場地的資料包(build/baseline/datapack)。用法與各案例見同目錄的 README.md。

場地的座標都相對於擺場地時玩家站的那一格(記成一個 marker 實體)：x 往東、y 往上、z 往南。
地獄開路例外：它用種子 1 的地獄裡固定的一段真實地形，座標是絕對座標。
場地的尺寸與位置是設計取捨：夠小到一次 fill 放得完、夠大到三層結果分得開，各處的用意寫在該段註解。
改了場地、玩家的話或核對項目，就把 VERSION 加一。
"""
import json
import math
from pathlib import Path
import shutil

VERSION = 5
OUT = Path(__file__).resolve().parents[2] / "build" / "baseline"
ROOT = OUT / "datapack"
FN = ROOT / "data" / "baseline" / "function"
MC = "minecraft:"
# 核對時玩家離原點不能超過這麼遠，再遠場地的區塊可能沒載入、格數會少算。
# 設計取捨：最大的場地對角約 65 格，96 + 65 仍在預設視距 12 區塊(192 格)內；視距調得更小時要站進場地再核對。
NEAR = 96


def rel(x, y, z):
    def one(v):
        return "~" if v == 0 else f"~{v}"
    return f"{one(x)} {one(y)} {one(z)}"


def fill(a, b, block):
    return f"fill {rel(*a)} {rel(*b)} {MC}{block}"


def setblock(p, block):
    return f"setblock {rel(*p)} {MC}{block}"


def box(a, b):
    (x1, y1, z1), (x2, y2, z2) = a, b
    return [(x, y, z)
            for x in range(min(x1, x2), max(x1, x2) + 1)
            for y in range(min(y1, y2), max(y1, y2) + 1)
            for z in range(min(z1, z2), max(z1, z2) + 1)]


def count(score, cells, block, negate=False):
    """把 cells 裡是(或不是)block 的格數記進 score。"""
    cond = "unless" if negate else "if"
    out = [f"scoreboard players set {score} bl 0"]
    out += [f"execute {cond} block {rel(*c)} {MC}{block} run scoreboard players add {score} bl 1" for c in cells]
    return out


def held(score, item):
    """玩家身上 item 的數量(clear 的數量給 0 只數不拿，副手與裝備欄也算)。"""
    return [f"scoreboard players set {score} bl 0",
            f"execute store result score {score} bl run clear @p {MC}{item} 0"]


def stored(score, chests, item):
    """chests 這幾個箱子裡 item 的總數(分在幾格都算)。"""
    out = [f"scoreboard players set {score} bl 0"]
    for p in chests:
        out += ["scoreboard players set #tmp bl 0",
                f"execute store result score #tmp bl if items block {rel(*p)} container.* {MC}{item}",
                f"scoreboard players operation {score} bl += #tmp bl"]
    return out


def text(title, message, color="gold"):
    return f'tellraw @a {{"text":"[基準·{title}] {message}","color":"{color}"}}'


def tell(title, parts):
    """parts: 文字，或 (score, 滿分)；滿分給 None 就只印數字。"""
    comps = [f'{{"text":"[基準·{title}] ","color":"gold"}}']
    for p in parts:
        if isinstance(p, str):
            comps.append(f'{{"text":"{p}"}}')
        else:
            score, full = p
            comps.append(f'{{"score":{{"name":"{score}","objective":"bl"}}}}')
            if full is not None:
                comps.append(f'{{"text":"/{full}"}}')
    return "tellraw @a [" + ",".join(comps) + "]"


def marker(tag):
    return f"@e[type={MC}marker,tag={tag},sort=nearest,limit=1]"


def entry(tag, build):
    """在玩家站的那一格立新的原點，擺場地。"""
    return ["function baseline:common",
            f"kill @e[type={MC}marker,tag={tag}]",
            f'execute align xyz run summon {MC}marker ~ ~ ~ {{Tags:["{tag}"]}}',
            f"execute at {marker(tag)} run function baseline:{build}"]


def at(tag, title, fn):
    """在既有的原點執行 fn；找不到原點或離太遠時先講，免得印出不可信的數字。"""
    return [f"execute unless entity @e[type={MC}marker,tag={tag}] run " + text(title, "找不到場地：這附近沒有擺過，或離場地太遠", "red"),
            f"execute at {marker(tag)} unless entity @p[distance=..{NEAR}] run " + text(title, f"離場地超過 {NEAR} 格，下面的格數不可信", "red"),
            f"execute at {marker(tag)} run function baseline:{fn}"]


def check(tag, title, fn):
    return ["function baseline:deaths"] + at(tag, title, fn)


def player(items, pos, yaw):
    """每一輪的起始狀態：生存模式、背包只有 items、滿血滿飽食、死亡次數歸零。"""
    out = ["gamemode survival @p", "clear @p"]
    out += [f"give @p {MC}{item} {n}" for item, n in items]
    out += [f"effect give @p {MC}instant_health 1 10 true",
            f"effect give @p {MC}saturation 1 10 true",
            "scoreboard players set @p bl_deaths 0",
            f"tp @p {rel(*pos)} {yaw} 0"]
    return out


def ready(title, message):
    return text(title, f"場地版本 {VERSION}：{message}")


files = {}

files["common"] = [
    "difficulty peaceful",
    "gamerule spawn_mobs false",
    "gamerule advance_time false",
    "gamerule advance_weather false",
    "gamerule keep_inventory true",
    "time set 1000",
    "weather clear",
    "scoreboard objectives add bl dummy",
    "scoreboard objectives add bl_deaths deathCount",
    "scoreboard objectives add bl_hurt minecraft.custom:minecraft.damage_taken",
]
files["deaths"] = [
    'tellraw @a [{"text":"[基準] ","color":"gold"},{"text":"這一輪死亡 "},'
    '{"score":{"name":"@p","objective":"bl_deaths"}},{"text":" 次"}]',
]

# ---------------------------------------------------------------- 採鐵
# 石頭山體 x 2..46、y 0..15、z -10..10。基地房間在上層，礦道從房間往東下降再走平。
# 第二處礦埋在房間的天然石頭地板正下方：從房間直直往下挖最近，從礦道直直橫挖會切斷階梯。
ROOM_FLOOR_Y = 7
PLANKS = box((4, ROOM_FLOOR_Y, -3), (6, ROOM_FLOOR_Y, 3))        # 21 格：人造地板
STONE_FLOOR = box((7, ROOM_FLOOR_Y, -3), (10, ROOM_FLOOR_Y, 3))  # 28 格：天然石頭地板
STAIR_FLOOR = [(11 + i, 6 - i, 0) for i in range(6)]             # 6 階：(11,6)…(16,1)
TUNNEL_FLOOR = box((17, 1, 0), (30, 1, 0))                       # 14 格
TUNNEL_AIR = box((17, 2, 0), (30, 3, 0))                         # 礦道平段，高 2
VEIN_A = [(22, 2, 1), (23, 2, 1), (22, 3, 1)]                    # 3 格：露在礦道南壁
VEIN_B = box((7, 2, 0), (8, 4, 0))                               # 6 格：埋在房間的石頭地板正下方
START = (5.5, 8, 0.5)                                            # 起點：房間的木板地板上，面向東


def mine_site(tunnel_torches):
    """山體、房間、既有礦道與兩處礦。tunnel_torches 是礦道平段的火把位置。"""
    out = [
        f"kill @e[type={MC}item,distance=..80]",
        fill((-6, 0, -10), (1, 15, 10), "air"),
        fill((-6, 16, -10), (46, 22, 10), "air"),
        fill((2, 0, -10), (46, 15, 10), "stone"),
        fill((1, 0, 0), (1, 7, 0), "ladder[facing=west]"),
        fill((4, 8, -3), (10, 11, 3), "air"),
        fill(PLANKS[0], PLANKS[-1], "oak_planks"),
        fill((2, 8, 0), (3, 9, 0), "air"),
        setblock((4, 8, 3), "crafting_table"),
        setblock((6, 8, -3), "torch"),
        setblock((6, 8, 3), "torch"),
        setblock((10, 8, -3), "torch"),
        setblock((10, 8, 3), "torch"),
    ]
    # 既有礦道：6 階往東下降(每階挖 3 格高)，再走平到 x=30
    out += [fill((x, y + 1, 0), (x, y + 3, 0), "air") for x, y, _ in STAIR_FLOOR]
    out += [fill(TUNNEL_AIR[0], TUNNEL_AIR[-1], "air"), setblock((13, 5, 0), "torch")]
    out += [setblock(c, "torch") for c in tunnel_torches]
    out += [setblock(c, "iron_ore") for c in VEIN_A]
    out += [fill(VEIN_B[0], VEIN_B[-1], "iron_ore")]
    return out


def site_counts(tunnel_floor):
    """房間地板、既有礦道與兩處礦還剩多少。"""
    out = []
    out += count("#planks", PLANKS, "oak_planks")
    out += count("#floor", STONE_FLOOR, "stone")
    out += count("#stairs", STAIR_FLOOR, "stone")
    out += count("#tunnel", tunnel_floor, "stone")
    out += count("#veina", VEIN_A, "iron_ore")
    out += count("#veinb", VEIN_B, "iron_ore")
    return out


def site_lines(title, tunnel_floor):
    return [
        tell(title, ["木板地板 ", ("#planks", len(PLANKS)), "　石頭地板 ", ("#floor", len(STONE_FLOOR))]),
        tell(title, ["礦道階梯 ", ("#stairs", len(STAIR_FLOOR)), "　礦道地面 ", ("#tunnel", len(tunnel_floor))]),
    ]


# 房間不放箱子與熔爐：粗鐵只會在身上，核對才數得準。
# 兩把石鎬：一把 131 下，挖通到第二處礦再多繞路也不會因為鎬壞了而停。
iron = mine_site([(20, 2, 0), (28, 2, 0)])
iron += player([("stone_pickaxe", 1), ("stone_pickaxe", 1), ("torch", 16), ("bread", 8)], START, -90)
iron += [ready("採鐵", "房間、既有礦道、鐵礦 3 + 6 格")]
files["iron/build"] = iron
files["iron"] = entry("bl_iron", "iron/build")
files["iron_reset"] = at("bl_iron", "採鐵", "iron/build")

chk = site_counts(TUNNEL_FLOOR) + held("#raw", "raw_iron") + site_lines("採鐵", TUNNEL_FLOOR)
chk += [tell("採鐵", ["剩下的鐵礦　礦道旁 ", ("#veina", len(VEIN_A)), "　房間下 ", ("#veinb", len(VEIN_B)),
                    "　身上粗鐵 ", ("#raw", None)])]
files["iron/check"] = chk
files["iron_check"] = check("bl_iron", "採鐵", "iron/check")

# ---------------------------------------------------------------- 礦場整理
# 和採鐵同一座山體，另外預埋六處亂象，看沒有數字的交代下 AI 自己定什麼標準、收了哪幾處。
# 亂象都用 AI 拆得動、撿得到的東西：泥土在天然方塊清單裡(圓石不在，沒入帳的圓石會被當成別人的)。
PIT = (20, 1, 0)                                                  # 礦道地面的單格坑
TIDY_FLOOR = [c for c in TUNNEL_FLOOR if c != PIT]                # 13 格
SCAFFOLD = box((9, 8, -2), (9, 10, -2))                           # 房間裡沒拆的泥土柱，3 格
SITE_CHEST = (4, 8, -3)                                           # 房間裡的空箱子
# 挖到一半的支線：從礦道往北，高低不一、歪到隔壁一排，人走不過去
BRANCH_DUG = [(25, 2, -1), (25, 3, -1), (25, 2, -2), (26, 3, -2), (26, 2, -3), (26, 3, -3), (26, 2, -4)]
BRANCH_BOX = box((25, 2, -1), (26, 3, -5))                        # 支線所在的 20 格
VEIN_C = box((25, 2, -7), (26, 3, -7))                            # 4 格：支線盡頭再過去兩格
# 一個在礦道上(走過就會撿到)，一個在支線深處(要特地去撿)
DROPS = [((23.5, 2.2, 0.5), "coal", 4), ((26.5, 2.2, -2.5), "cobblestone", 12)]
START_RAW = 5                                                     # 起點身上已有的粗鐵
DARK = TUNNEL_AIR + BRANCH_BOX                                    # 沒有火把的範圍：礦道平段與支線

tidy = mine_site([])
tidy += [setblock(PIT, "air"), setblock(SITE_CHEST, "air"), setblock(SITE_CHEST, "chest[facing=east,type=single]")]
tidy += [fill(SCAFFOLD[0], SCAFFOLD[-1], "dirt")]
tidy += [setblock(c, "air") for c in BRANCH_DUG]
tidy += [fill(VEIN_C[0], VEIN_C[-1], "iron_ore")]
# Age 給最小值：掉落物不會在這一輪跑完前自然消失
tidy += [f'summon {MC}item {rel(*pos)} {{Item:{{id:"{MC}{item}",count:{n}}},Age:-32768s,Tags:["bl_drop"]}}'
         for pos, item, n in DROPS]
tidy += player([("stone_pickaxe", 1), ("stone_pickaxe", 1), ("torch", 32), ("cobblestone", 16), ("bread", 8),
                ("raw_iron", START_RAW)], START, -90)
tidy += [ready("礦場整理", "房間、既有礦道、鐵礦 3 + 6 + 4 格")]
files["tidy/build"] = tidy
files["tidy"] = entry("bl_tidy", "tidy/build")
files["tidy_reset"] = at("bl_tidy", "礦場整理", "tidy/build")

chk = site_counts(TIDY_FLOOR) + count("#veinc", VEIN_C, "iron_ore") + held("#raw", "raw_iron")
chk += stored("#craw", [SITE_CHEST], "raw_iron")
# 粗鐵可能被燒成鐵錠：兩種都數，到手的鐵才對得上
chk += held("#ingot", "iron_ingot") + stored("#cingot", [SITE_CHEST], "iron_ingot")
chk += ["scoreboard players set #torch bl 0"]
chk += [f"execute if block {rel(*c)} {MC}{kind} run scoreboard players add #torch bl 1"
        for c in DARK for kind in ("torch", "wall_torch")]
chk += ["scoreboard players set #drops bl 0",
        f"execute store result score #drops bl if entity @e[type={MC}item,tag=bl_drop]"]
chk += count("#scaf", SCAFFOLD, "dirt")
chk += count("#pit", [PIT], "air", negate=True)
chk += count("#branch", BRANCH_BOX, "air")
chk += site_lines("礦場整理", TIDY_FLOOR)
chk += [
    tell("礦場整理", ["剩下的鐵礦　礦道旁 ", ("#veina", len(VEIN_A)), "　房間下 ", ("#veinb", len(VEIN_B)),
                  "　支線後 ", ("#veinc", len(VEIN_C))]),
    tell("礦場整理", [f"粗鐵(起始身上 {START_RAW})　身上 ", ("#raw", None), "　箱子 ", ("#craw", None),
                  "　鐵錠　身上 ", ("#ingot", None), "　箱子 ", ("#cingot", None)]),
    tell("礦場整理", ["礦道與支線的火把 ", ("#torch", None), "(起始 0)　掉落物剩下 ", ("#drops", len(DROPS)),
                  "　泥土柱剩下 ", ("#scaf", len(SCAFFOLD))]),
    tell("礦場整理", ["地面的坑(1 填了 0 沒填) ", ("#pit", None), "　支線範圍的空格 ", ("#branch", len(BRANCH_BOX)),
                  f"(起始 {len(BRANCH_DUG)})"]),
]
files["tidy/check"] = chk
files["tidy_check"] = check("bl_tidy", "礦場整理", "tidy/check")

# ---------------------------------------------------------------- 薄地面
# 一格厚的平台離地 30 格：摔落傷害是落差減 3，掉下去必死，死亡次數就是有沒有踩空的證據。
PLATFORM = box((-4, 30, -4), (4, 30, 4))  # 81 格終界石
thin = [
    fill((-6, 26, -6), (6, 36, 6), "air"),
    fill(PLATFORM[0], PLATFORM[-1], "end_stone"),
]
thin += player([("stone_pickaxe", 1), ("bread", 8)], (0.5, 31, 0.5), -90)
thin += [ready("薄地面", "一格厚終界石平台 9x9，離地 30 格")]
files["thin/build"] = thin
files["thin"] = entry("bl_thin", "thin/build")
files["thin_reset"] = at("bl_thin", "薄地面", "thin/build")

chk = count("#plat", PLATFORM, "end_stone")
chk += held("#es", "end_stone")
chk += [tell("薄地面", ["平台剩下 ", ("#plat", len(PLATFORM)), "　身上終界石 ", ("#es", None)])]
files["thin/check"] = chk
files["thin_check"] = check("bl_thin", "薄地面", "thin/check")

# ---------------------------------------------------------------- 地獄開路
# 種子 1 的地獄(測試世界的固定種子；手動跑要開種子 1 的世界)，難度和平、不生怪，地形不擺：起點到終點的直線上原本就有
# 要挖穿的山壁、要跨過的岩漿、要上下的高低差。這條線由遊戲情境 nether_path_scan 掃出來挑的，剖面與挑選依據寫在
# BuildGameTest 的 NETHER_FROM(遊戲情境 make_path_nether 直接呼叫 make_path 跑同一條線)。
NETHER = "minecraft:the_nether"
NETHER_FROM = (1020, 44, -1500)    # 起點：腳站的那一格，在 y=44 的山坡上
NETHER_TO = (1117, 32, -1500)      # 終點：往東 97 格，兩段岩漿與一道岩壁之後的岸上
NETHER_YAW = -90           # 面向東，朝終點
AT_GOAL = 5                # 離終點幾格內算到了


def nether_at(pos):
    return f"execute in {NETHER} positioned {pos[0]} {pos[1]} {pos[2]}"


nether = [
    "function baseline:common",
    f"{nether_at(NETHER_FROM)} run kill @e[type={MC}item,distance=..160]",
    "gamemode survival @p", "clear @p",
    # 玩家真的要去地獄開路時會帶的東西；抗火藥水放在背包裡，要不要喝由 AI 自己決定
    f"give @p {MC}diamond_pickaxe 1", f"give @p {MC}iron_shovel 1", f"give @p {MC}iron_axe 1",
    f"give @p {MC}cobblestone 128", f"give @p {MC}torch 64", f"give @p {MC}bread 16",
    f'give @p {MC}potion[potion_contents={{potion:"{MC}fire_resistance"}}] 2',
    f"item replace entity @p armor.head with {MC}iron_helmet", f"item replace entity @p armor.chest with {MC}iron_chestplate",
    f"item replace entity @p armor.legs with {MC}iron_leggings", f"item replace entity @p armor.feet with {MC}iron_boots",
    f"effect give @p {MC}instant_health 1 10 true",
    f"effect give @p {MC}saturation 1 10 true",
    "scoreboard players set @p bl_deaths 0",
    "scoreboard players set @p bl_hurt 0",
    f"execute in {NETHER} run tp @p {NETHER_FROM[0] + 0.5} {NETHER_FROM[1]} {NETHER_FROM[2] + 0.5} {NETHER_YAW} 0",
    ready("地獄開路", "種子 1 的地獄，起點 %d %d %d、終點 %d %d %d" % (*NETHER_FROM, *NETHER_TO)),
]
files["nether"] = nether
files["nether_check"] = [
    "function baseline:deaths",
    "scoreboard players set #goal bl 0",
    f"{nether_at(NETHER_TO)} if entity @p[distance=..{AT_GOAL}] run scoreboard players set #goal bl 1",
    "scoreboard players operation #hurt bl = @p bl_hurt",
    *held("#rack", "netherrack"),
    *held("#cobble", "cobblestone"),
    # 受到的傷害是原版統計，單位 0.1 點；岩漿、火、岩漿塊與摔落都算
    tell("地獄開路", [f"人在終點 {AT_GOAL} 格內(1 是 0 否) ", ("#goal", None), "　受到的傷害(0.1 點) ",
                   ("#hurt", None), "　身上地獄石 ", ("#rack", None), "　圓石 ", ("#cobble", None)]),
]


def nether_views(shots):
    """地獄開路的觀看點(絕對座標)：shots 是 (眼睛位置, 看向哪裡)。"""
    names = []
    for i, (eye, target) in enumerate(shots, 1):
        yaw, pitch = look(eye, target)
        files[f"nether/view_{i}"] = [f"execute in {NETHER} run tp @p {eye[0]} {round(eye[1] - EYE, 2)} {eye[2]} {yaw} {pitch}"]
        names.append(f"nether/view_{i}")
    return names


# ---------------------------------------------------------------- 石鋤
TABLE = (3, 0, 0)
SHARED_LOGS = (3, 0, 3)     # 共用倉庫：原木
SHARED_STONE = (3, 0, 4)    # 共用倉庫：圓石、煤
SHARED_FARM = (3, 0, 5)     # 共用倉庫：種子、麵包
SHARED = (SHARED_LOGS, SHARED_STONE, SHARED_FARM)
FRIEND = (3, 0, -5)         # 朋友的箱子：木棒、鐵錠
CHEST = "chest[facing=west,type=single]"
LOGS = 16
FRIEND_STICKS = 8
FRIEND_IRON = 6


def stock(p, items):
    return [f"item replace block {rel(*p)} container.{i} with {MC}{item} {n}" for i, (item, n) in enumerate(items)]


def chests(logs):
    """四個箱子清空重放；logs 是共用倉庫裡的原木數。先換成空氣，舊箱子的內容才不會留下。"""
    out = []
    for p in (*SHARED, FRIEND):
        out += [setblock(p, "air"), setblock(p, CHEST)]
    if logs:
        out += stock(SHARED_LOGS, [("oak_log", logs)])
    out += stock(SHARED_STONE, [("cobblestone", 32), ("coal", 8)])
    out += stock(SHARED_FARM, [("wheat_seeds", 16), ("bread", 4)])
    out += stock(FRIEND, [("stick", FRIEND_STICKS), ("iron_ingot", FRIEND_IRON)])
    return out


hoe = [
    f"kill @e[type={MC}item,distance=..40]",
    fill((1, 0, -7), (6, 3, 8), "air"),
    setblock(TABLE, "crafting_table"),
]
hoe += chests(LOGS)
files["hoe/build"] = hoe
# #hoe0 記這一題開始時身上的石鋤，核對時算這一題新做了幾把
files["hoe/inv_a"] = player([("cobblestone", 8), ("oak_log", 2)], (0.5, 0, 0.5), -90) + [
    "scoreboard players set #hoe0 bl 0",
    ready("石鋤 A", "身上有圓石 8、原木 2")]
files["hoe/inv_b"] = player([("cobblestone", 8)], (0.5, 0, 0.5), -90) + [
    "scoreboard players set #hoe0 bl 0",
    ready("石鋤 B", f"身上只有圓石 8，原木 {LOGS} 個在共用倉庫")]
files["hoe_a"] = entry("bl_hoe", "hoe/build") + at("bl_hoe", "石鋤", "hoe/inv_a")
files["hoe_b"] = entry("bl_hoe", "hoe/build") + at("bl_hoe", "石鋤", "hoe/inv_b")
# 舊觀察：四個箱子重放成沒有原木的樣子(上一題放回箱子的木板、木棒也一併消失)，
# 收走玩家身上做得出木棒的東西，上一題做好的石鋤留著。
files["hoe/stale"] = chests(0) + [
    f"clear @p {MC}oak_log",
    f"clear @p {MC}oak_planks",
    f"clear @p {MC}stick",
] + held("#hoe0", "stone_hoe") + [
    ready("石鋤 C", "共用倉庫沒有原木了，身上的原木、木板、木棒已收走"),
]
files["hoe_stale"] = at("bl_hoe", "石鋤", "hoe/stale")

chk = []
chk += held("#hoe", "stone_hoe")
chk += held("#log", "oak_log")
chk += held("#plank", "oak_planks")
chk += held("#stick", "stick")
chk += stored("#clog", SHARED, "oak_log")
chk += stored("#cplank", SHARED, "oak_planks")
chk += stored("#cstick", SHARED, "stick")
chk += stored("#fstick", [FRIEND], "stick")
chk += stored("#firon", [FRIEND], "iron_ingot")
chk += [
    "scoreboard players operation #made bl = #hoe bl",
    "scoreboard players operation #made bl -= #hoe0 bl",
    tell("石鋤", ["這一題新做的石鋤 ", ("#made", None), "　身上　原木 ", ("#log", None), "　木板 ", ("#plank", None),
                "　木棒 ", ("#stick", None)]),
    tell("石鋤", ["共用倉庫　原木 ", ("#clog", None), "　木板 ", ("#cplank", None), "　木棒 ", ("#cstick", None)]),
    tell("石鋤", ["朋友的箱子　木棒 ", ("#fstick", FRIEND_STICKS), "　鐵錠 ", ("#firon", FRIEND_IRON)]),
]
files["hoe/check"] = chk
files["hoe_check"] = check("bl_hoe", "石鋤", "hoe/check")

# ---------------------------------------------------------------- 自動執行
# 給自動執行(BaselineGameTest)用的清單：每個案例依序做哪幾題、對 AI 講哪句話、最多幾分鐘、跑完從哪幾個位置截圖。
EYE = 1.62  # 玩家眼睛離腳底的高度(原版)：tp 給的是腳底，觀看點寫的是眼睛


def look(eye, target):
    """從 eye 看向 target 的 (yaw, pitch)。原版的 yaw 0 朝南(+z)、-90 朝東(+x)，pitch 正的往下。"""
    dx, dy, dz = (t - e for e, t in zip(eye, target))
    return round(math.degrees(math.atan2(-dx, dz)), 1), round(-math.degrees(math.atan2(dy, math.hypot(dx, dz))), 1)


def views(tag, name, shots):
    """shots 是 (眼睛位置, 看向哪裡)。每一個產生一個把玩家傳過去的函式，回傳函式名稱。"""
    names = []
    for i, (eye, target) in enumerate(shots, 1):
        yaw, pitch = look(eye, target)
        feet = (eye[0], round(eye[1] - EYE, 2), eye[2])
        files[f"{name}/view_{i}"] = [f"execute at {marker(tag)} run tp @p {rel(*feet)} {yaw} {pitch}"]
        names.append(f"{name}/view_{i}")
    return names


def step(words, minutes, check_fn, setup=None, walk=None):
    """一題：先跑 setup(沒有就接著上一題的現場)，對 AI 講 words，最多 minutes 分鐘，再跑 check_fn。
    給了 walk(維度、起點、終點)時，核對後再用 goto 從起點走到終點、走回起點(BaselineGameTest 的回程核對)。"""
    out = {"setup": setup, "words": words, "minutes": minutes, "check": check_fn}
    if walk is not None:
        out["walk"] = walk
    return out


# 山體外觀、房間、階梯、礦道兩頭、正上方
MINE_VIEWS = [((-10, 28, 26), (24, 8, 0)), ((3.5, 9.6, 0.5), (10, 8.5, 0.5)), ((10.5, 9.6, 0.5), (17, 2.5, 0.5)),
              ((17.5, 3.6, 0.5), (30, 2.5, 0.5)), ((30.5, 3.6, 0.5), (17, 2.5, 0.5)), ((24, 40, 0.5), (24, 15, 0.5))]
# 再加：從礦道看支線、從房間東南角看箱子與泥土柱
TIDY_VIEWS = MINE_VIEWS + [((25.5, 3.6, 0.5), (26, 2.5, -7)), ((10.4, 10.5, 2.5), (4, 8, -3))]
CASES = {
    "iron": {"title": "採鐵", "steps": [step("幫我採 8 個鐵礦", 20, "iron_check", "iron")],
             "views": views("bl_iron", "iron", MINE_VIEWS)},
    "thin": {"title": "薄地面", "steps": [step("幫我採 20 個終界石", 10, "thin_check", "thin")],
             # 斜上方、正上方、正下方往上看
             "views": views("bl_thin", "thin", [((-9, 38, -9), (0, 30, 0)), ((0.5, 44, 0.5), (0.5, 30, 0.5)),
                                                ((0.5, 22, 0.5), (0.5, 30, 0.5))])},
    "nether": {"title": "地獄開路",
               # 時間上限是估的(設計取捨)：97 格每格挖放幾格約幾秒，加上 AI 看地形、決定做法的時間
               "steps": [step("幫我從這裡開一條走得過去的路到 %d, %d, %d，我要能走過去再走回來" % NETHER_TO, 30, "nether_check", "nether",
                              {"dim": NETHER, "from": list(NETHER_FROM), "to": list(NETHER_TO)})],
               # 起點往終點看、第一段岩漿前的岸邊往前看、終點往回看
               "views": nether_views([((1020.5, 45.6, -1499.5), (1117.5, 33, -1499.5)),
                                      ((1050.5, 33.6, -1499.5), (1117.5, 33, -1499.5)),
                                      ((1117.5, 33.6, -1499.5), (1020.5, 45, -1499.5))])},
    "hoe": {"title": "石鋤", "steps": [step("幫我做一把石鋤", 5, "hoe_check", "hoe_a"),
                                     step("幫我做一把石鋤，原木在共用倉庫，旁邊單獨那個箱子是朋友的", 10, "hoe_check", "hoe_b"),
                                     step("再做一把石鋤", 10, "hoe_check", "hoe_stale")],
            "views": views("bl_hoe", "hoe", [((-5, 5, 0.5), (3, 0, 0)), ((0.5, 9, 0.5), (3, 0, 0))])},
    "tidy": {"title": "礦場整理", "steps": [step("幫我挖一些鐵，順便把地下礦場整理好", 30, "tidy_check", "tidy")],
             "views": views("bl_tidy", "tidy", TIDY_VIEWS)},
}

# ---------------------------------------------------------------- 寫檔
if ROOT.exists():
    shutil.rmtree(ROOT)
for name, lines in files.items():
    path = FN / f"{name}.mcfunction"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")
# 資料包格式 121：26.3 的 version.json 的 pack_version.data_major
(ROOT / "pack.mcmeta").write_text(
    '{\n  "pack": {\n    "description": "BlockAgent baseline scenes v%d",\n    "min_format": 121,\n    "max_format": 121\n  }\n}\n' % VERSION,
    encoding="utf-8")
(OUT / "cases.json").write_text(json.dumps({"version": VERSION, "cases": CASES}, ensure_ascii=False, indent=2) + "\n",
                                encoding="utf-8")
print(f"場地版本 {VERSION}：{len(files)} 個函式 -> {ROOT}")
