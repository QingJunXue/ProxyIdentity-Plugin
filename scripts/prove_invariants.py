"""独立运行：python -m pip install z3-solver==4.15.4.0；python scripts/prove_invariants.py。
检查算法的抽象模型，不从 Java 自动提取语义。unknown 和不满足预期都失败。
"""
from z3 import (And, BitVecs, Bools, BoolVal, Extract, If, Implies,
                Ints, Not, Or, Solver, sat, unsat)


def check(name, assumptions, claim, expected=unsat):
    solver = Solver()
    solver.set(timeout=10000)
    solver.add(assumptions)
    if solver.check() != sat:
        raise AssertionError(f'{name}: 前提不可满足或超时')
    solver.add(Not(claim))
    result = solver.check()
    if result != expected:
        raise AssertionError(f'{name}: {result}，预期 {expected}，{solver.reason_unknown() if result != sat else solver.model()}')
    print(name, result, solver.model() if result == sat else '')


# 1. 检查任意一次扩容和头部完成的索引；计数均为数学整数。
b, n, c, h, j = Ints('buffered incoming capacity header index')
limit = 4096
bounds = And(0 <= b, b <= c, c <= limit, n >= 0, b + n <= 2147483647)
available = If(b + n < limit, b + n, limit)
first = If(And(b < 128, available > 128), 128, available)
more, enabled_now = Bools('more enabledNow')
t = If(enabled_now, If(more, available, first), b)
check('首轮读取界限', bounds, And(b <= first, first <= available, Implies(b < 128, first <= 128)))
check('至多两次读完', And(bounds, first < available), first >= 128)
grow = If(t > 2 * c, t, 2 * c)
capacity = If(t <= c, c, If(grow <= limit, grow, limit))
check('前缀扩容', bounds, And(b <= t, t <= capacity, capacity <= limit, t - b <= n))
check('剥头与尾片索引', And(bounds, b < h, h <= t, 0 <= j, j < b + n - h),
      And(h - b <= n, h - b + j < n, b + (h - b + j) == h + j))
check('合并片段', And(bounds, 0 <= j, j < b + n),
      And(t + (b + n - t) == b + n, Implies(j >= t, And(0 <= j - b, j - b < n))))
check('旧版禁用时漏掉前缀', And(bounds, b == 1, n == 35), n == b + n, sat)

# 2. 对任一固定身份，初态 (未见, 0)。有限状态归纳步与活动性无关。
seen, present, active = Bools('seen present active')
count, = Ints('count')
unique = lambda seen, count: And(count >= 0, count <= If(seen, 1, 0))
check('去重初态', True, unique(BoolVal(False), 0))
check('去重归纳步', unique(seen, count),
      unique(Or(seen, present), count + If(And(present, Not(seen), active), 1, 0)))

# 3. 同一挂载期的添加/注册；关闭是串行化的状态转移。
registered, pending, enabled, closed = Bools('registered pending enabled closed')
start = And(registered, enabled, Not(pending))
check('注册调度', True, And(Implies(Not(registered), Not(start)), Not(And(start, pending))))
# 若 addFirst 内同步回调移除，返回后才登记会留下不存在的挂载。
failed, removed = Bools('addFailed removedDuringAdd')
attached = And(Not(failed), Not(removed))
check('旧版挂载记录滞留', And(Not(failed), removed), Not(failed) == attached, sat)
reserved = BoolVal(True)
after_callback = If(removed, False, reserved)
check('先登记再回滚', True, If(failed, False, after_callback) == attached)

remove = lambda stopped, attached: If(And(Not(stopped), attached), 1, 0)
check('关闭两次', True, remove(closed, present) + remove(True, False) <= 1)

# 4. 空集的命中必为假；快照捕获旧数据库，而不是读取可变全局字段。
ip, empty, old, new, swapped = Bools('ipBlocked empty oldHit newHit swapped')
permit = lambda hit: And(Not(ip), Or(empty, Not(hit)))
check('空集短路', empty, permit(old) == Not(ip))
check('旧版快照漂移', And(Not(ip), Not(empty), swapped, old, Not(new)),
      permit(old) == permit(If(swapped, new, old)), sat)

# 5. 发布和失效互斥；为不回绕的世代号证明过期性在后续转换中保持。
g, current, delta = Ints('generation current delta')
check('旧任务失效', And(g <= current, delta >= 1), g != current + delta)
check('失效保持', And(g < current, delta >= 0), g < current + delta)

# 6. 对两个任意位向量，逐字节掩码的比较与高 p 位相等完全等价。
for width in (32, 128):
    a, b = BitVecs('a b', width)
    equivalent = []
    for prefix in range(width + 1):
        k, r = divmod(prefix, 8)
        def octet(addr, i):
            return Extract(width - 8*i - 1, width - 8*i - 8, addr)
        parts = [octet(a, i) == octet(b, i) for i in range(k)]
        if r:
            mask = (255 << (8-r)) & 255
            parts.append(octet(a, k) & mask == octet(b, k) & mask)
        equivalent.append(And(*parts) == ((a ^ b) & (((1 << prefix) - 1) << (width-prefix)) == 0))
    check(f'全部 {width} 位前缀', True, And(*equivalent))

# 7. 三段版本号比较，对所有允许的数值成立，不覆盖字符串解析。
x, y, z, u, v, w = Ints('x y z u v w')
base = 10**9
valid = And(*(And(i >= 0, i < base) for i in (x, y, z, u, v, w)))
ordered = Or(x < u, And(x == u, y < v), And(x == u, y == v, z < w))
check('正式版本序', valid, ordered == ((x * base + y) * base + z < (u * base + v) * base + w))
