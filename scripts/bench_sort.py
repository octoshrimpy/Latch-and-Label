#!/usr/bin/env python3
"""Tests and benchmarks SortPlanner: the working tree against a git ref (default HEAD).

Compiles both real Java planners, feeds them identical random layouts, replays every plan in
Python to prove it sorts correctly, and compares how many chest opens each one needs.

    python3 scripts/bench_sort.py [--baseline REF] [--layouts N] [--rtt-ms MS]
"""
import argparse, math, pathlib, random, shutil, subprocess, sys, tempfile, time

ROOT = pathlib.Path(__file__).resolve().parent.parent
PLANNER = "src/client/java/com/latchandlabel/client/sort/SortPlanner.java"
COOLDOWN_TICKS = 3  # ChestGroupSortService.OP_COOLDOWN_TICKS

DRIVER = """
import java.util.*;
public class Driver {
    public static void main(String[] args) {
        Scanner in = new Scanner(System.in);
        while (in.hasNextInt()) {
            int freeInv = in.nextInt(), n = in.nextInt(), kinds = in.nextInt();
            Map<String, NAME.Variant> variants = new HashMap<>();
            for (int i = 0; i < kinds; i++) {
                String k = in.next();
                variants.put(k, new NAME.Variant(k, k, in.nextInt()));
            }
            List<NAME.ChestSnapshot> chests = new ArrayList<>();
            for (int c = 0; c < n; c++) {
                int cap = in.nextInt(), size = in.nextInt();
                Map<String, Integer> m = new HashMap<>();
                for (int i = 0; i < size; i++) m.put(in.next(), in.nextInt());
                chests.add(new NAME.ChestSnapshot(cap, m));
            }
            NAME.Plan p = NAME.plan(chests, variants, Map.of(), freeInv);
            System.out.println("P " + (p.complete() ? 1 : 0) + " " + p.visits().size());
            for (var v : p.visits()) {
                StringBuilder s = new StringBuilder("V " + v.chestIndex() + " " + v.expectedContents().size());
                v.expectedContents().forEach((k, q) -> s.append(' ').append(k).append(' ').append(q));
                for (var m : v.moves()) s.append(' ').append(m.pull() ? 1 : 0).append(' ').append(m.variantKey()).append(' ').append(m.count());
                System.out.println(s);
            }
            for (int c = 0; c < n; c++) {
                StringBuilder s = new StringBuilder("T");
                p.targetByChest().getOrDefault(c, Map.of()).forEach((k, q) -> s.append(' ').append(k).append(' ').append(q));
                System.out.println(s);
            }
        }
    }
}
"""

# name, chests, slots per chest, item kinds, fill %, free inventory slots
SCENARIOS = [
    ("small, half full",     4, 27, 20,  50, 27),
    ("small, mostly full",   4, 27, 20,  85, 27),
    ("large, mixed",         8, 27, 60,  60, 27),
    ("large, nearly full",   8, 27, 60,  95, 27),
    ("double chests",        2, 54, 30,  70, 27),
    ("packed solid",         6, 27, 40, 100, 27),
    ("packed, 5 free slots", 6, 27, 40, 100,  5),
    ("packed, 2 free slots", 4, 27, 20, 100,  2),
]


def slots(bag, max_stack):
    return sum(math.ceil(count / max_stack[k]) for k, count in bag.items())


def layout(rng, chests, cap, kinds, fill):
    max_stack = {f"k{i:03d}": 16 if i % 10 == 0 else 64 for i in range(kinds)}
    result = []
    for _ in range(chests):
        bag = {}
        for _ in range(cap):
            if rng.randrange(100) >= fill:
                continue
            k = rng.choice(list(max_stack))
            bag[k] = bag.get(k, 0) + (16 if max_stack[k] == 16 else rng.randint(1, 64))
        while slots(bag, max_stack) > cap:
            k = next(iter(bag))
            bag[k] -= 1
            if not bag[k]:
                del bag[k]
        result.append(bag)
    return max_stack, result


def encode(free_inv, cap, max_stack, chests):
    words = [free_inv, len(chests), len(max_stack)]
    for k, m in max_stack.items():
        words += [k, m]
    for bag in chests:
        words += [cap, len(bag)]
        for k, v in bag.items():
            words += [k, v]
    return " ".join(map(str, words))


def pairs(words):
    return {words[i]: int(words[i + 1]) for i in range(0, len(words), 2)}


def parse(lines, chest_count):
    plans = []
    it = iter(lines)
    for line in it:
        _, complete, visit_count = line.split()
        visits = []
        for _ in range(int(visit_count)):
            w = next(it).split()[1:]
            end = 2 + 2 * int(w[1])
            moves = [(w[i] == "1", w[i + 1], int(w[i + 2])) for i in range(end, len(w), 3)]
            visits.append((int(w[0]), pairs(w[2:end]), moves))
        targets = [pairs(next(it).split()[1:]) for _ in range(chest_count)]
        plans.append((complete == "1", visits, targets))
    return plans


def replay(chests, cap, max_stack, free_inv, plan):
    """Runs a plan against its own model of the chests; raises AssertionError on any illegal step."""
    complete, visits, targets = plan
    assert complete, "planner refused a feasible layout"
    bags = [dict(c) for c in chests]
    inv = {}
    for index, expected, moves in visits:
        assert bags[index] == expected, "chest does not match the plan's expectation"
        for pull, key, count in moves:
            src, dst = (bags[index], inv) if pull else (inv, bags[index])
            assert 0 < count <= src.get(key, 0), "moved items that are not there"
            src[key] -= count
            if not src[key]:
                del src[key]
            dst[key] = dst.get(key, 0) + count
            assert slots(inv, max_stack) <= free_inv, "inventory overflow"
            assert slots(bags[index], max_stack) <= cap, "chest overflow"
    assert not inv, "items left in inventory"
    assert bags == targets, "chests not at target"


def opens(plan, chest_count):
    """Multiplayer total: read every chest, run the plan, arrange untouched ones, verify every chest."""
    visits = plan[1]
    untouched = chest_count - len({v[0] for v in visits})
    return chest_count + len(visits) + untouched + (chest_count if visits else 0)


def compile_planner(java_dir, name, source, work):
    out = work / name
    out.mkdir()
    source = source.replace("package com.latchandlabel.client.sort;", "")
    source = source.replace("public final class SortPlanner", f"final class {name}")
    source = source.replace("private SortPlanner()", f"private {name}()")
    (out / f"{name}.java").write_text(source)
    (out / "Driver.java").write_text(DRIVER.replace("NAME", name))
    subprocess.run([java_dir / "javac", "-d", out, out / f"{name}.java", out / "Driver.java"], check=True)
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--baseline", default="HEAD", help="git ref to compare the working tree against")
    ap.add_argument("--layouts", type=int, default=200, help="random layouts per scenario")
    ap.add_argument("--rtt-ms", type=int, default=100, help="server round trip used for the time estimate")
    args = ap.parse_args()

    javac = shutil.which("javac")
    if not javac:
        sys.exit("javac not found on PATH")
    java_dir = pathlib.Path(javac).resolve().parent
    seconds_per_open = (COOLDOWN_TICKS + max(1, math.ceil(args.rtt_ms / 50))) / 20

    baseline = subprocess.run(["git", "show", f"{args.baseline}:{PLANNER}"], cwd=ROOT,
                              check=True, capture_output=True, text=True).stdout
    failed = False
    with tempfile.TemporaryDirectory() as tmp:
        work = pathlib.Path(tmp)
        builds = {"Old": compile_planner(java_dir, "Old", baseline, work),
                  "New": compile_planner(java_dir, "New", (ROOT / PLANNER).read_text(), work)}
        print(f"baseline={args.baseline}  layouts={args.layouts}  rtt={args.rtt_ms}ms\n")
        print(f"{'scenario':22} {'sort opens':>15} {'total opens':>15} {'est. seconds':>15} {'faster':>7} {'worse':>6}")
        for name, n, cap, kinds, fill, free_inv in SCENARIOS:
            rng = random.Random(name)
            cases = [layout(rng, n, cap, kinds, fill) for _ in range(args.layouts)]
            stdin = "\n".join(encode(free_inv, cap, m, c) for m, c in cases)
            plans = {}
            for build, out in builds.items():
                output = subprocess.run([java_dir / "java", "-cp", out, "Driver"], input=stdin,
                                        check=True, capture_output=True, text=True).stdout
                plans[build] = parse(output.splitlines(), n)
                assert len(plans[build]) == len(cases)
                for trial, ((max_stack, chests), plan) in enumerate(zip(cases, plans[build])):
                    try:
                        replay(chests, cap, max_stack, free_inv, plan)
                    except AssertionError as e:
                        print(f"FAIL {build} '{name}' layout {trial}: {e}")
                        failed = True
                        break
            visits = {b: sum(len(p[1]) for p in ps) / len(ps) for b, ps in plans.items()}
            total = {b: sum(opens(p, n) for p in ps) / len(ps) for b, ps in plans.items()}
            worse = sum(len(new[1]) > len(old[1]) for old, new in zip(plans["Old"], plans["New"]))
            print(f"{name:22} {visits['Old']:6.1f} -> {visits['New']:5.1f} "
                  f"{total['Old']:6.1f} -> {total['New']:5.1f} "
                  f"{total['Old'] * seconds_per_open:6.1f} -> {total['New'] * seconds_per_open:5.1f} "
                  f"{1 - total['New'] / total['Old']:6.0%} {worse:6}")
    print("\nFAILED" if failed else "\nevery plan replayed correctly")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
