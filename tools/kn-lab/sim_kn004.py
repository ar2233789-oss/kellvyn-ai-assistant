#!/usr/bin/env python3
"""Simulador em Python/numpy do treino KN-004 com RNG e ordem de inicialização Kotlin; atualizações NumPy ainda são aproximadas.

Reproduz: BPE com fallback de bytes + EOS, Transformer pré-LayerNorm com atenção causal, RoPE, SwiGLU,
perda só nos tokens da resposta, UM passo AdamW por token-alvo (batch 1), clipping 1.0, e os portões
(numérico + comportamental: acerto exato e F1 em TEST, decodificação gulosa). Serve para saber, em
segundos, se um corpus/configuração tem chance de passar antes de treinar no celular.
Não é bit a bit idêntico ao Kotlin: os pesos iniciais são iguais após arredondamento Float32, mas as atualizações NumPy em precisão dupla ainda diferem da aritmética Float32 do app.

Checagem da retropropagação: python3 sim_kn004.py --check
"""
import json, re, math, hashlib, time, sys, argparse
from collections import Counter
import numpy as np

SPLIT_SEED = 64  # Fixed intent-stratified family holdout salt.

def norm(s): return re.sub(r"[\W_]+", " ", s.lower()).strip()


class JavaRandom:
    """java.util.Random compatible 48-bit LCG (nextInt and nextDouble)."""
    MULTIPLIER = 0x5DEECE66D
    ADDEND = 0xB
    MASK = (1 << 48) - 1

    def __init__(self, seed):
        self.state = (int(seed) ^ self.MULTIPLIER) & self.MASK

    def next(self, bits):
        self.state = (self.state * self.MULTIPLIER + self.ADDEND) & self.MASK
        return self.state >> (48 - bits)

    def next_int(self, bound):
        if bound <= 0:
            raise ValueError("bound must be positive")
        if (bound & -bound) == bound:
            return (bound * self.next(31)) >> 31
        while True:
            bits = self.next(31)
            value = bits % bound
            if bits - value + (bound - 1) < (1 << 31):
                return value

    def next_double(self):
        # Same 26+27-bit construction used by java.util.Random.nextDouble().
        return ((self.next(26) << 27) + self.next(27)) / float(1 << 53)

    def shuffle(self, values):
        for index in range(len(values), 1, -1):
            swap = self.next_int(index)
            values[index - 1], values[swap] = values[swap], values[index - 1]


def kotlin_float_array(size, random, limit):
    """Mirror FloatArray(size) { ((nextDouble()*2-1)*limit).toFloat() }."""
    rounded_limit = float(np.float32(limit))
    values = (
        np.float32((random.next_double() * 2.0 - 1.0) * rounded_limit)
        for _ in range(size)
    )
    # Keep Float32-rounded Kotlin values in float64 arrays for stable NumPy gradients.
    return np.fromiter(values, dtype=np.float32, count=size).astype(np.float64)


def kotlin_initialization_check():
    model = KN(V=8, d=8, H=2, f=12, L=1, seed=7)
    expected = np.array([
        0.2825474739074707,
        0.3051691949367523,
        -0.18578191101551056,
        0.48656314611434937,
        0.2549639046192169,
        -0.18136662244796753,
        -0.46450158953666687,
        0.4285542666912079,
    ], dtype=np.float64)
    actual = model.P["E"][0]
    if not np.array_equal(actual, expected):
        raise AssertionError(
            "KN-004 initial embeddings differ from java.util.Random(7): "
            f"actual={actual.tolist()} expected={expected.tolist()}"
        )


def family_key(prompt, record_id=None):
    if record_id:
        parts = record_id.split("_")
        if parts[0] in ("kn004v2", "kn004v3", "kn004v4") and len(parts) >= 4 and re.fullmatch(r"\d{2}", parts[-1]) and re.fullmatch(r"\d{2}", parts[-2]):
            return "_".join(parts[:-1])
    return norm(prompt)


def split_of(prompt, record_id=None):
    if record_id:
        parts = record_id.split("_")
        is_v4 = (
            parts[0] == "kn004v4" and len(parts) >= 5 and
            re.fullmatch(r"\d{2}", parts[-3]) and
            re.fullmatch(r"\d{2}", parts[-2]) and
            re.fullmatch(r"\d{2}", parts[-1])
        )
        if is_v4:
            family_count = int(parts[-3])
            family_index = int(parts[-2])
            intent = "_".join(parts[1:-3])
            if family_count >= 4 and 0 <= family_index < family_count and intent:
                order = sorted(
                    range(family_count),
                    key=lambda item: hashlib.sha256(
                        f"{SPLIT_SEED}\0{intent}\0{item:02d}".encode()
                    ).hexdigest()
                )
                rank = order.index(family_index)
                if rank < 2:
                    return "TEST"
                if rank == 2:
                    return "VALIDATION"
                return "TRAIN"

        is_v3 = (
            parts[0] == "kn004v3" and len(parts) >= 5 and
            re.fullmatch(r"\d{2}", parts[-3]) and
            re.fullmatch(r"\d{2}", parts[-2]) and
            re.fullmatch(r"\d{2}", parts[-1])
        )
        if is_v3:
            family_count = int(parts[-3])
            family_index = int(parts[-2])
            intent = "_".join(parts[1:-3])
            if family_count >= 3 and 0 <= family_index < family_count and intent:
                order = sorted(
                    range(family_count),
                    key=lambda item: hashlib.sha256(
                        f"{SPLIT_SEED}\0{intent}\0{item:02d}".encode()
                    ).hexdigest()
                )
                rank = order.index(family_index)
                held_out = max(1, family_count // 10)
                if rank < held_out:
                    return "TEST"
                if rank < 2 * held_out:
                    return "VALIDATION"
                return "TRAIN"
    key = family_key(prompt, record_id)
    digest = hashlib.sha256(f"{SPLIT_SEED}\0{key}".encode()).hexdigest()
    shard = int(digest[:8], 16) % 100
    return "TRAIN" if shard < 80 else "VALIDATION" if shard < 90 else "TEST"


# ---------------- BPE ----------------
class BPE:
    def __init__(self, merges):
        self.merges = merges  # lista de (a,b)
        self.eos = 256 + len(merges)
        self.vocab = self.eos + 1
        self.bytes = {i: bytes([i]) for i in range(256)}
        for i, (a, b) in enumerate(merges): self.bytes[256 + i] = self.bytes[a] + self.bytes[b]
    @staticmethod
    def train(texts, max_merges):
        seqs = [list(t.encode("utf-8")) for t in texts]; merges = []
        for m in range(max_merges):
            c = Counter()
            for s in seqs:
                for i in range(len(s) - 1): c[(s[i], s[i + 1])] += 1
            if not c: break
            best = max(c.items(), key=lambda kv: (kv[1], -(kv[0][0] << 32 | kv[0][1])))[0]
            tid = 256 + m; merges.append(best); a, b = best
            for k, s in enumerate(seqs):
                out, i = [], 0
                while i < len(s):
                    if i + 1 < len(s) and s[i] == a and s[i + 1] == b: out.append(tid); i += 2
                    else: out.append(s[i]); i += 1
                seqs[k] = out
        return BPE(merges)
    def encode(self, text):
        s = list(text.encode("utf-8"))
        for m, (a, b) in enumerate(self.merges):
            tid = 256 + m; out, i = [], 0
            while i < len(s):
                if i + 1 < len(s) and s[i] == a and s[i + 1] == b: out.append(tid); i += 2
                else: out.append(s[i]); i += 1
            s = out
        return s
    def decode(self, ids):
        return b"".join(self.bytes[i] for i in ids if i != self.eos).decode("utf-8", errors="replace")

# ---------------- Modelo ----------------
class KN:
    def __init__(self, V, d=32, H=4, f=64, L=2, seed=7):
        self.V, self.d, self.H, self.f, self.L, self.hd = V, d, H, f, L, d // H
        r = JavaRandom(seed)

        def random_array(size, limit):
            return kotlin_float_array(size, r, limit).reshape(-1)

        def xavier(input_size, output_size):
            limit = math.sqrt(6.0 / (input_size + output_size))
            return random_array(input_size * output_size, limit).reshape(input_size, output_size)

        P = {"E": random_array(V * d, math.sqrt(3.0 / d)).reshape(V, d)}
        for l in range(L):
            for n in ("q", "k", "v", "o"):
                P[f"W{n}{l}"] = xavier(d, d)
            P[f"g1{l}"] = np.ones(d); P[f"b1{l}"] = np.zeros(d)
            P[f"g2{l}"] = np.ones(d); P[f"b2{l}"] = np.zeros(d)
            P[f"Wg{l}"] = xavier(d, f)
            P[f"Wu{l}"] = xavier(d, f)
            P[f"Wd{l}"] = xavier(f, d)
        P["Wout"] = xavier(d, V)
        P["bout"] = np.zeros(V)
        self.P = P
        self.m = {k: np.zeros_like(v) for k, v in P.items()}; self.v = {k: np.zeros_like(v) for k, v in P.items()}; self.t = 0
        hd = self.hd; self.inv = 10000.0 ** (-2.0 * np.arange(hd // 2) / hd)
    def nparams(self): return sum(v.size for v in self.P.values())
    def _rot(self, x, pos, inverse=False):
        # x: (T,H,hd) -> rotação por pares (2i,2i+1)
        ang = pos[:, None] * self.inv[None, :]
        c, s = np.cos(ang)[:, None, :], np.sin(ang)[:, None, :]
        if inverse: s = -s
        a, b = x[..., 0::2], x[..., 1::2]
        out = np.empty_like(x); out[..., 0::2] = a * c - b * s; out[..., 1::2] = a * s + b * c
        return out
    @staticmethod
    def _ln(x, g, b, eps=1e-5):
        mu = x.mean(-1, keepdims=True); var = ((x - mu) ** 2).mean(-1, keepdims=True); inv = 1 / np.sqrt(var + eps)
        xh = (x - mu) * inv; return xh * g + b, (xh, inv)
    @staticmethod
    def _ln_back(dy, g, cache):
        xh, inv = cache; dxh = dy * g
        dx = inv * (dxh - dxh.mean(-1, keepdims=True) - xh * (dxh * xh).mean(-1, keepdims=True))
        return dx, (dy * xh).sum(0), dy.sum(0)
    def forward(self, ids, keep=False):
        P, d, H, hd = self.P, self.d, self.H, self.hd; T = len(ids)
        x = P["E"][ids]; pos = np.arange(T); caches = []
        mask = np.triu(np.ones((T, T), bool), 1)
        for l in range(self.L):
            h, c1 = self._ln(x, P[f"g1{l}"], P[f"b1{l}"])
            q = (h @ P[f"Wq{l}"]).reshape(T, H, hd); k = (h @ P[f"Wk{l}"]).reshape(T, H, hd); v = (h @ P[f"Wv{l}"]).reshape(T, H, hd)
            qr, kr = self._rot(q, pos), self._rot(k, pos)
            sc = np.einsum("thd,shd->hts", qr, kr) / math.sqrt(hd); sc = np.where(mask[None], -1e30, sc)
            sc -= sc.max(-1, keepdims=True); p = np.exp(sc); p /= p.sum(-1, keepdims=True)
            ctx = np.einsum("hts,shd->thd", p, v).reshape(T, d); x_mid = x + ctx @ P[f"Wo{l}"]
            h2, c2 = self._ln(x_mid, P[f"g2{l}"], P[f"b2{l}"])
            gate = h2 @ P[f"Wg{l}"]; up = h2 @ P[f"Wu{l}"]; sg = 1 / (1 + np.exp(-gate)); act = gate * sg; s = act * up
            x_out = x_mid + s @ P[f"Wd{l}"]
            if keep: caches.append((x, h, c1, qr, kr, v, p, ctx, x_mid, h2, c2, gate, up, sg, act, s))
            x = x_out
        logits = x[-1] @ P["Wout"] + P["bout"]
        return (logits, (ids, x, caches)) if keep else logits
    def loss_grad(self, ids, target):
        P = self.P; logits, (ids, xf, caches) = self.forward(ids, keep=True); T = len(ids); d, H, hd = self.d, self.H, self.hd
        lg = logits - logits.max(); pr = np.exp(lg); pr /= pr.sum(); loss = -math.log(pr[target] + 1e-300)
        G = {k: np.zeros_like(v) for k, v in P.items()}
        dl = pr.copy(); dl[target] -= 1
        G["Wout"] = np.outer(xf[-1], dl); G["bout"] = dl
        dx = np.zeros((T, d)); dx[-1] = P["Wout"] @ dl; pos = np.arange(T)
        for l in reversed(range(self.L)):
            x, h, c1, qr, kr, v, p, ctx, x_mid, h2, c2, gate, up, sg, act, s = caches[l]
            ds = dx @ P[f"Wd{l}"].T; G[f"Wd{l}"] = s.T @ dx
            dgate = ds * up * (sg + gate * sg * (1 - sg)); dup = ds * act
            G[f"Wg{l}"] = h2.T @ dgate; G[f"Wu{l}"] = h2.T @ dup
            dh2 = dgate @ P[f"Wg{l}"].T + dup @ P[f"Wu{l}"].T
            dxm, G[f"g2{l}"], G[f"b2{l}"] = self._ln_back(dh2, P[f"g2{l}"], c2); dx_mid = dx + dxm
            G[f"Wo{l}"] = ctx.T @ dx_mid; dctx = (dx_mid @ P[f"Wo{l}"].T).reshape(T, H, hd)
            dp = np.einsum("thd,shd->hts", dctx, v); dv = np.einsum("hts,thd->shd", p, dctx)
            dsc = p * (dp - (dp * p).sum(-1, keepdims=True)) / math.sqrt(hd)
            dqr = np.einsum("hts,shd->thd", dsc, kr); dkr = np.einsum("hts,thd->shd", dsc, qr)
            dq, dk = self._rot(dqr, pos, True), self._rot(dkr, pos, True)
            dq, dk, dv = dq.reshape(T, d), dk.reshape(T, d), dv.reshape(T, d)
            G[f"Wq{l}"] = h.T @ dq; G[f"Wk{l}"] = h.T @ dk; G[f"Wv{l}"] = h.T @ dv
            dh = dq @ P[f"Wq{l}"].T + dk @ P[f"Wk{l}"].T + dv @ P[f"Wv{l}"].T
            dx1, G[f"g1{l}"], G[f"b1{l}"] = self._ln_back(dh, P[f"g1{l}"], c1); dx = dx_mid + dx1
        np.add.at(G["E"], ids, dx)
        return loss, G
    def step(self, G, lr=0.003, wd=0.01, clip=1.0, b1=0.9, b2=0.999, eps=1e-8):
        gn = math.sqrt(sum((g ** 2).sum() for g in G.values())); sc = min(1.0, clip / (gn + 1e-12)); self.t += 1
        for k, g in G.items():
            g = g * sc; self.m[k] = b1 * self.m[k] + (1 - b1) * g; self.v[k] = b2 * self.v[k] + (1 - b2) * g * g
            mh = self.m[k] / (1 - b1 ** self.t); vh = self.v[k] / (1 - b2 ** self.t)
            self.P[k] -= lr * (mh / (np.sqrt(vh) + eps) + wd * self.P[k])

def grad_check():
    m = KN(V=20, d=8, H=2, f=12, L=2, seed=3); ids = [1, 5, 7, 2, 9]; tgt = 4
    kotlin_initialization_check()
    loss, G = m.loss_grad(ids, tgt); worst = 0
    rng = np.random.default_rng(0)
    for k in m.P:
        flat = m.P[k].reshape(-1); i = int(rng.integers(flat.size)); old = flat[i]; h = 1e-5
        flat[i] = old + h; lp, _ = m.loss_grad(ids, tgt); flat[i] = old - h; lm, _ = m.loss_grad(ids, tgt); flat[i] = old
        num = (lp - lm) / (2 * h); ana = G[k].reshape(-1)[i]; worst = max(worst, abs(num - ana) / (abs(num) + abs(ana) + 1e-9))
    return worst

# ---------------- Dados, treino, portões ----------------
def load(path, epochs=40, merges=192, max_examples=1_000, max_retained_utf8_bytes=480_000):
    """Mirror KellvynJsonlCorpusReader: ranked candidates, quotas and resource budgets."""
    if epochs < 1 or merges < 0 or max_examples < 3 or max_retained_utf8_bytes < 6:
        raise ValueError("epochs, merges, max_examples or byte budget are invalid")
    rows = [json.loads(line) for line in open(path, encoding="utf-8")]
    for row in rows:
        row["split"] = split_of(row["prompt"], row.get("id"))

    def candidate_rank(row):
        content_hash = hashlib.sha256(
            (row["prompt"] + "\0" + row["completion"]).encode()
        ).hexdigest()
        row["_content_hash"] = content_hash
        return hashlib.sha256(
            f"{SPLIT_SEED}\0{row['id']}\0{content_hash}".encode()
        ).hexdigest()

    ordered = sorted(rows, key=candidate_rank)
    train_quota = max_examples * 80 // 100
    validation_quota = max_examples * 10 // 100
    test_quota = max_examples - train_quota - validation_quota

    validation_bytes = max_retained_utf8_bytes // 6
    test_bytes = max_retained_utf8_bytes // 6
    train_bytes = max_retained_utf8_bytes - validation_bytes - test_bytes
    train_target_budget = 3_000_000 // epochs
    tokenizer_training_budget = (40_000_000 // merges) if merges > 0 else (1 << 62)
    max_tokenizer_input_bytes = min(
        65_536,
        (40_000_000 // merges) if merges > 0 else 65_536
    )
    max_steps_per_example = 50_000 // epochs

    specs = {
        "TRAIN": (train_quota, train_bytes, train_target_budget, tokenizer_training_budget, False),
        "VALIDATION": (validation_quota, validation_bytes, 1 << 62, 1 << 62, True),
        "TEST": (test_quota, test_bytes, 1 << 62, 1 << 62, True),
    }
    selected = {name: [] for name in specs}
    usage = {name: [0, 0, 0] for name in specs}
    heldout_families = {name: set() for name in ("VALIDATION", "TEST")}
    heldout_test_prompts = set()

    for row in ordered:
        split = row["split"]
        if split not in specs:
            continue
        quota, byte_budget, target_budget, tokenizer_budget, unique_by_family = specs[split]

        family = family_key(row["prompt"], row.get("id"))
        prompt_hash = norm(row["prompt"])
        if unique_by_family:
            if family in heldout_families[split]:
                continue
            if split == "TEST" and prompt_hash in heldout_test_prompts:
                continue

        prompt_bytes = len(row["prompt"].encode("utf-8"))
        completion_bytes = len(row["completion"].encode("utf-8"))
        if prompt_bytes > max_tokenizer_input_bytes or completion_bytes > max_tokenizer_input_bytes:
            continue
        if completion_bytes + 1 > max_steps_per_example:
            continue

        retained_bytes = sum(
            len(str(row[field]).encode("utf-8"))
            for field in (
                "id", "prompt", "completion", "permission", "licenseId",
                "sourceReference", "rightsEvidence"
            )
        )
        target_bytes = completion_bytes + 1 if split == "TRAIN" else 0
        tokenizer_bytes = prompt_bytes + completion_bytes if split == "TRAIN" else 0
        if (retained_bytes > byte_budget or target_bytes > target_budget or
                tokenizer_bytes > tokenizer_budget):
            continue

        used = usage[split]
        if (len(selected[split]) >= quota or
                used[0] + retained_bytes > byte_budget or
                used[1] + target_bytes > target_budget or
                used[2] + tokenizer_bytes > tokenizer_budget):
            # Rows are ranked ascending; the current row is lower priority than all retained rows.
            continue

        selected[split].append(row)
        used[0] += retained_bytes
        used[1] += target_bytes
        used[2] += tokenizer_bytes
        if unique_by_family:
            heldout_families[split].add(family)
            if split == "TEST":
                heldout_test_prompts.add(prompt_hash)

    flattened = [row for name in specs for row in selected[name]]
    flattened.sort(key=candidate_rank)
    unique = []
    seen_ids = set()
    seen_content = set()
    seen_test_prompts = set()
    for row in flattened:
        if row["id"] in seen_ids or row["_content_hash"] in seen_content:
            continue
        if row["split"] == "TEST":
            prompt_hash = norm(row["prompt"])
            if prompt_hash in seen_test_prompts:
                continue
            seen_test_prompts.add(prompt_hash)
        seen_ids.add(row["id"])
        seen_content.add(row["_content_hash"])
        row.pop("_content_hash", None)
        unique.append(row)
    return unique


def examples_tokens(rows, tok, ctx):
    out = []
    for r in rows:
        p = tok.encode(r["prompt"]); c = tok.encode(r["completion"]) + [tok.eos]
        out.append((p, c))
    return out

def mean_loss(model, exs, ctx):
    tot, n = 0.0, 0
    for p, c in exs:
        seq = p + c
        for i in range(len(c)):
            context = (seq[:len(p) + i])[-ctx:]
            lg = model.forward(context); lg = lg - lg.max(); lp = lg - math.log(np.exp(lg).sum()); tot += -lp[c[i]]; n += 1
    return tot / n

def decode_greedy(model, tok, prompt_ids, ctx, max_new=96, rep=0.12, temp=0.1):
    gen = []
    for _ in range(max_new):
        lg = model.forward((prompt_ids + gen)[-ctx:]); lg = lg - lg.max(); lp = lg - math.log(np.exp(lg).sum())
        score = lp / temp
        for t, n in Counter(gen).items(): score[t] -= rep * n
        t = int(np.argmax(score))
        if t == tok.eos: break
        gen.append(t)
    return tok.decode(gen)

def f1(a, b):
    A, B = norm(a).split(), norm(b).split()
    if not A or not B: return float(A == B)
    ov = sum((Counter(A) & Counter(B)).values())
    if ov == 0: return 0.0
    p, r = ov / len(A), ov / len(B); return 2 * p * r / (p + r)

def run(path, d, f, L, merges, epochs, lr, ctx=256, log=True):
    """Treino ATUAL do app: um passo AdamW por token-alvo, na ordem dos exemplos."""
    rows = load(path, epochs=epochs, merges=merges)
    tr = [r for r in rows if r["split"] == "TRAIN"]; va = [r for r in rows if r["split"] == "VALIDATION"]; te = [r for r in rows if r["split"] == "TEST"]
    tok = BPE.train([r["prompt"] for r in tr] + [r["completion"] for r in tr], merges)
    model = KN(tok.vocab, d=d, H=4, f=f, L=L)
    Xtr, Xva, Xte = (examples_tokens(s, tok, ctx) for s in (tr, va, te))
    steps = sum(len(c) for _, c in Xtr) * epochs
    print(f"config d={d} f={f} L={L} merges={merges} epochs={epochs} lr={lr} | V={tok.vocab} params={model.nparams():,} | treino={len(tr)} val={len(va)} teste={len(te)} | passos={steps:,}", flush=True)
    v0 = mean_loss(model, Xva, ctx); base = math.log(tok.vocab); t0 = time.time(); done = 0
    for ep in range(epochs):
        for p, c in Xtr:
            seq = p + c
            for i in range(len(c)):
                context = (seq[:len(p) + i])[-ctx:]
                loss, G = model.loss_grad(context, c[i]); model.step(G, lr=lr); done += 1
            if log and done % 4000 < len(c): print(f"  passo {done:,}/{steps:,}  {time.time()-t0:.0f}s", flush=True)
    v1 = mean_loss(model, Xva, ctx); t1 = mean_loss(model, Xte, ctx)
    em, f1s, n = 0, 0.0, len(te)
    for r in te:
        out = decode_greedy(model, tok, tok.encode(r["prompt"]), ctx); exp = r["completion"]
        em += int(norm(out) == norm(exp)); f1s += f1(out, exp)
    gate_num = v1 < 0.9 * base and v1 <= 0.95 * v0 and abs(t1 - v1) <= 0.5
    gate_beh = n >= 20 and em / n >= 0.6 and f1s / n >= 0.8
    print(f"  perda val inicial={v0:.3f} final={v1:.3f} teste={t1:.3f} | uniforme ln(V)={base:.3f} | portão numérico: {'PASSA' if gate_num else 'FALHA'}")
    print(f"  TEST n={n}: acerto exato={em/n:.1%} F1={f1s/n:.3f} | portão comportamental: {'PASSA' if gate_beh else 'FALHA'} | {time.time()-t0:.0f}s")

if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--corpus", default="corpus/kn_seed_pt_v1.jsonl"); ap.add_argument("--d", type=int, default=32)
    ap.add_argument("--f", type=int, default=64); ap.add_argument("--layers", type=int, default=2)
    ap.add_argument("--merges", type=int, default=64); ap.add_argument("--epochs", type=int, default=1)
    ap.add_argument("--lr", type=float, default=0.003); ap.add_argument("--check", action="store_true")
    a = ap.parse_args()
    if a.check:
        print(f"checagem de gradiente (pior erro relativo): {grad_check():.2e}"); sys.exit()
    run(a.corpus, a.d, a.f, a.layers, a.merges, a.epochs, a.lr)
