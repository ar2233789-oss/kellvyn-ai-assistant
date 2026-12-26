#!/usr/bin/env python3
"""KN-004 treinado com teacher forcing + mini-lote + épocas embaralhadas + agenda de taxa (proposta de Fase A).
Mesmo modelo e mesmos portões do sim_kn004.py; muda só COMO se treina.

Verificação matemática:  python3 sim_tf.py --check
  - gradiente analítico x diferenças finitas
  - perda de uma passada == média das perdas por token do treino atual (devem ser iguais)
Treino:                  python3 sim_tf.py --epochs 50 --merges 192
Scheduled sampling:      padrão 15%; experimento configurável com --ss-max e --ss-start.
"""
import math, time, sys, argparse
import numpy as np
from sim_kn004 import *

def scheduled_sampling_probability(epoch, epochs, start_fraction=0.25, maximum=0.15):
    if epochs < 1 or not 0.0 <= start_fraction < 1.0 or not 0.0 <= maximum <= 0.5:
        raise ValueError("invalid scheduled-sampling schedule")
    progress = 1.0 if epochs == 1 else epoch / float(epochs - 1)
    if progress <= start_fraction:
        return 0.0
    ramp = min(1.0, max(0.0, (progress - start_fraction) / (1.0 - start_fraction)))
    return float(np.float32(maximum * ramp))


def scheduled_learning_rate(learning_rate, step, total_steps):
    warmup_steps = max(1, math.ceil(total_steps * 0.05))
    if step < warmup_steps:
        return learning_rate * (step + 1) / warmup_steps
    decay_intervals = max(1, total_steps - warmup_steps - 1)
    progress = (step - warmup_steps) / decay_intervals
    progress = min(1.0, max(0.0, progress))
    factor = 0.1 + 0.9 * 0.5 * (1.0 + math.cos(math.pi * progress))
    return learning_rate * factor


class KNTF(KN):
    def loss_grad_tf(self, ids, n_prompt, input_ids=None):
        """Targets remain ids[1:], while input_ids may contain sampled model prefixes."""
        P, d, H, hd = self.P, self.d, self.H, self.hd
        if input_ids is None:
            x_in = np.asarray(ids[:-1], dtype=np.int64)
        else:
            if len(input_ids) != len(ids):
                raise ValueError("scheduled-sampling input and gold target sequence differ in length")
            x_in = np.asarray(input_ids[:-1], dtype=np.int64)
        targets = np.array(ids[1:]); T = len(x_in); pos = np.arange(T)
        x = P["E"][x_in]; caches = []; mask_c = np.triu(np.ones((T, T), bool), 1)
        for l in range(self.L):
            h, c1 = self._ln(x, P[f"g1{l}"], P[f"b1{l}"])
            q = (h @ P[f"Wq{l}"]).reshape(T, H, hd); k = (h @ P[f"Wk{l}"]).reshape(T, H, hd); v = (h @ P[f"Wv{l}"]).reshape(T, H, hd)
            qr, kr = self._rot(q, pos), self._rot(k, pos)
            sc = np.einsum("thd,shd->hts", qr, kr) / math.sqrt(hd); sc = np.where(mask_c[None], -1e30, sc)
            sc -= sc.max(-1, keepdims=True); p = np.exp(sc); p /= p.sum(-1, keepdims=True)
            ctx = np.einsum("hts,shd->thd", p, v).reshape(T, d); x_mid = x + ctx @ P[f"Wo{l}"]
            h2, c2 = self._ln(x_mid, P[f"g2{l}"], P[f"b2{l}"])
            gate = h2 @ P[f"Wg{l}"]; up = h2 @ P[f"Wu{l}"]; sg = 1 / (1 + np.exp(-gate)); act = gate * sg; s = act * up
            caches.append((x, h, c1, qr, kr, v, p, ctx, x_mid, h2, c2, gate, up, sg, act, s)); x = x_mid + s @ P[f"Wd{l}"]
        logits = x @ P["Wout"] + P["bout"]
        lg = logits - logits.max(-1, keepdims=True); pr = np.exp(lg); pr /= pr.sum(-1, keepdims=True)
        m = np.zeros(T); m[n_prompt - 1:] = 1.0; n = m.sum()
        loss = float(-(np.log(pr[np.arange(T), targets] + 1e-300) * m).sum() / n)
        dl = pr.copy(); dl[np.arange(T), targets] -= 1; dl *= (m / n)[:, None]
        G = {k_: np.zeros_like(v_) for k_, v_ in P.items()}
        G["Wout"] = x.T @ dl; G["bout"] = dl.sum(0); dx = dl @ P["Wout"].T
        for l in reversed(range(self.L)):
            x0, h, c1, qr, kr, v, p, ctx, x_mid, h2, c2, gate, up, sg, act, s = caches[l]
            ds = dx @ P[f"Wd{l}"].T; G[f"Wd{l}"] = s.T @ dx
            dgate = ds * up * (sg + gate * sg * (1 - sg)); dup = ds * act
            G[f"Wg{l}"] = h2.T @ dgate; G[f"Wu{l}"] = h2.T @ dup
            dh2 = dgate @ P[f"Wg{l}"].T + dup @ P[f"Wu{l}"].T
            dxm, G[f"g2{l}"], G[f"b2{l}"] = self._ln_back(dh2, P[f"g2{l}"], c2); dx_mid = dx + dxm
            G[f"Wo{l}"] = ctx.T @ dx_mid; dctx = (dx_mid @ P[f"Wo{l}"].T).reshape(T, H, hd)
            dp = np.einsum("thd,shd->hts", dctx, v); dv = np.einsum("hts,thd->shd", p, dctx)
            dsc = p * (dp - (dp * p).sum(-1, keepdims=True)) / math.sqrt(hd)
            dqr = np.einsum("hts,shd->thd", dsc, kr); dkr = np.einsum("hts,thd->shd", dsc, qr)
            dq, dk = self._rot(dqr, pos, True).reshape(T, d), self._rot(dkr, pos, True).reshape(T, d); dv = dv.reshape(T, d)
            G[f"Wq{l}"] = h.T @ dq; G[f"Wk{l}"] = h.T @ dk; G[f"Wv{l}"] = h.T @ dv
            dh = dq @ P[f"Wq{l}"].T + dk @ P[f"Wk{l}"].T + dv @ P[f"Wv{l}"].T
            dx1, G[f"g1{l}"], G[f"b1{l}"] = self._ln_back(dh, P[f"g1{l}"], c1); dx = dx_mid + dx1
        np.add.at(G["E"], x_in, dx)
        return loss, G

def tf_check():
    m = KNTF(V=20, d=8, H=2, f=12, L=2, seed=3); ids = [1, 5, 7, 2, 9, 4]; npmt = 3
    loss, G = m.loss_grad_tf(ids, npmt); worst = 0; rng = np.random.default_rng(1)
    for k in m.P:
        flat = m.P[k].reshape(-1); i = int(rng.integers(flat.size)); old = flat[i]; h = 1e-5
        flat[i] = old + h; lp, _ = m.loss_grad_tf(ids, npmt); flat[i] = old - h; lm, _ = m.loss_grad_tf(ids, npmt); flat[i] = old
        num = (lp - lm) / (2 * h); ana = G[k].reshape(-1)[i]; worst = max(worst, abs(num - ana) / (abs(num) + abs(ana) + 1e-9))
    m2 = KNTF(V=20, d=8, H=2, f=12, L=2, seed=3); per = []
    for i in range(npmt, len(ids)):
        l, _ = m2.loss_grad(ids[:i], ids[i]); per.append(l)
    # Providing the gold sequence as inputs must preserve the original teacher-forced loss.
    m3 = KNTF(V=20, d=8, H=2, f=12, L=2, seed=3)
    plain_loss, _ = m3.loss_grad_tf(ids, npmt)
    explicit_gold_loss, _ = m3.loss_grad_tf(ids, npmt, input_ids=list(ids))
    assert abs(plain_loss - explicit_gold_loss) < 1e-12
    assert scheduled_sampling_probability(0, 40) == 0.0
    assert scheduled_sampling_probability(9, 40) == 0.0
    assert scheduled_sampling_probability(39, 40) == np.float32(0.15)
    early_ramp = scheduled_sampling_probability(4, 40, start_fraction=0.1, maximum=0.45)
    middle_ramp = scheduled_sampling_probability(20, 40, start_fraction=0.1, maximum=0.45)
    assert 0.0 < early_ramp < middle_ramp < 0.45
    assert scheduled_sampling_probability(39, 40, start_fraction=0.1, maximum=0.45) == np.float32(0.45)
    kotlin_initialization_check()
    shuffled = list(range(10))
    JavaRandom(11).shuffle(shuffled)
    assert shuffled == [1, 5, 4, 0, 6, 7, 9, 3, 2, 8]
    assert abs(scheduled_learning_rate(0.003, 0, 100) - 0.0006) < 1.0e-12
    assert abs(scheduled_learning_rate(0.003, 4, 100) - 0.003) < 1.0e-12
    assert abs(scheduled_learning_rate(0.003, 99, 100) - 0.0003) < 1.0e-12
    return worst, abs(np.mean(per) - loss)

def fit(tr, d, f, L, merges, epochs, lr=0.003, batch=8, seed=11, ctx=256, log=None, validation=None, sampling_max=0.15, sampling_start=0.25):
    """Treina com teacher forcing; devolve modelo, tokenizer e loss inicial de validação."""
    tok = BPE.train([r["prompt"] for r in tr] + [r["completion"] for r in tr], merges)
    m = KNTF(tok.vocab, d=d, H=4, f=f, L=L)
    X = examples_tokens(tr, tok, ctx)
    rng = JavaRandom(seed)
    initial_validation_loss = (
        mean_loss(m, examples_tokens(validation, tok, ctx), ctx)
        if validation is not None else None
    )
    nb = math.ceil(len(X) / batch); total = nb * epochs; step = 0; t0 = time.time()
    for ep in range(epochs):
        order = list(range(len(X))); rng.shuffle(order); eloss = 0.0
        sampling_probability = scheduled_sampling_probability(
            ep, epochs, start_fraction=sampling_start, maximum=sampling_max
        )
        for b in range(nb):
            idx = order[b * batch:(b + 1) * batch]; acc = None; bl = 0.0
            sampling_seed = 7 ^ 11 ^ (ep * 1_000_003) ^ (b * 97_409) ^ step
            sampling_rng = JavaRandom(sampling_seed)
            for i in idx:
                p, c = X[i]
                gold_ids = p + c
                model_input_ids = None
                if sampling_probability > 0.0 and len(c) > 1:
                    sampled_prefix = []
                    rolling_context = list(p)
                    for gold_token in c[:-1]:
                        selected_token = gold_token
                        if sampling_rng.next(24) / float(1 << 24) < sampling_probability:
                            context = np.asarray(rolling_context[-ctx:], dtype=np.int64)
                            predicted_token = int(np.argmax(m.forward(context)))
                            if predicted_token != tok.eos:
                                selected_token = predicted_token
                        sampled_prefix.append(selected_token)
                        rolling_context.append(selected_token)
                    model_input_ids = p + sampled_prefix + [c[-1]]
                l, G = m.loss_grad_tf(gold_ids, len(p), input_ids=model_input_ids); bl += l
                if acc is None: acc = G
                else:
                    for k in acc: acc[k] += G[k]
            for k in acc: acc[k] /= len(idx)
            lr_t = scheduled_learning_rate(lr, step, total)
            m.step(acc, lr=lr_t); step += 1; eloss += bl / len(idx)
        if log and ((ep + 1) % max(1, epochs // 6) == 0 or ep == epochs - 1):
            print(
                f"  época {ep+1}/{epochs} perda treino={eloss/nb:.3f} "
                f"scheduled_sampling={sampling_probability:.3f} | {time.time()-t0:.0f}s",
                flush=True
            )
    return m, tok, initial_validation_loss

def evaluate(m, tok, rows, ctx=256):
    em = 0; f1s = 0.0
    for r in rows:
        out = decode_greedy(m, tok, tok.encode(r["prompt"]), ctx); em += int(norm(out) == norm(r["completion"])); f1s += f1(out, r["completion"])
    return em / len(rows), f1s / len(rows)

def run_tf(path, d, f, L, merges, epochs, lr, batch, ctx=256, selection_only=False, sampling_max=0.15, sampling_start=0.25):
    rows = load(path, epochs=epochs, merges=merges)
    tr = [r for r in rows if r["split"] == "TRAIN"]; va = [r for r in rows if r["split"] == "VALIDATION"]; te = [r for r in rows if r["split"] == "TEST"]
    print(f"TF d={d} f={f} L={L} merges={merges} epochs={epochs} batch={batch} lr={lr} | treino={len(tr)} val={len(va)} teste={len(te)}", flush=True)
    if any(row.get("id", "").startswith("kn004v4_") for row in rows):
        def intent_of(row):
            parts = row["id"].split("_")
            return "_".join(parts[1:-3])
        partitions = (("TRAIN", tr), ("VALIDATION", va))
        if not selection_only:
            partitions += (("TEST", te),)
        for name, partition in partitions:
            represented = {intent_of(row) for row in partition}
            if len(represented) != 48:
                raise AssertionError(
                    f"Kotlin selector parity: {name} represents {len(represented)} of 48 intents"
                )
        minimum_train = 1_000 if epochs == 40 else 100
        if selection_only:
            valid_shape = minimum_train <= len(tr) <= 1_200 and len(va) == 240
            expected_shape = f"TRAIN {minimum_train}..1200, VALIDATION 240"
            observed_shape = f"{len(tr)}/{len(va)}"
        else:
            valid_shape = minimum_train <= len(tr) <= 1_200 and len(va) == 240 and 400 <= len(te) <= 480
            expected_shape = f"TRAIN {minimum_train}..1200, VALIDATION 240, TEST 400..480"
            observed_shape = f"{len(tr)}/{len(va)}/{len(te)}"
        if not valid_shape:
            raise AssertionError(
                f"Kotlin selector parity failed for epochs={epochs}: expected "
                f"{expected_shape}; got {observed_shape}"
            )
    t0 = time.time()
    m, tok, v0 = fit(
        tr, d, f, L, merges, epochs, lr, batch, ctx=ctx, log=True, validation=va,
        sampling_max=sampling_max, sampling_start=sampling_start
    )
    Xva = examples_tokens(va, tok, ctx)
    v1 = mean_loss(m, Xva, ctx)
    base = math.log(tok.vocab)
    if selection_only:
        # Configuração é escolhida somente na VALIDATION. TEST não é tokenizado,
        # gerado nem usado para escolher hiperparâmetros nesta execução.
        em, f1s = evaluate(m, tok, va, ctx)
        gate_val = v1 < 0.9 * base and v1 <= 0.95 * v0
        print(
            f"  VALIDAÇÃO n={len(va)}: loss inicial={v0:.3f} final={v1:.3f}; "
            f"exact={em:.1%} F1={f1s:.3f}; scheduled_sampling_max={sampling_max:.2f}; "
            f"scheduled_sampling_start={sampling_start:.2f} | "
            f"portão exploratório de seleção: {'PASSA' if gate_val else 'FALHA'}; "
            f"total {time.time()-t0:.0f}s"
        )
        return
    Xte = examples_tokens(te, tok, ctx)
    t1 = mean_loss(m, Xte, ctx)
    em, f1s = evaluate(m, tok, te, ctx)
    gate_num = v1 < 0.9 * base and v1 <= 0.95 * v0 and abs(t1 - v1) <= 0.5
    gate_beh = len(te) >= 20 and em >= 0.6 and f1s >= 0.8
    print(f"  V={tok.vocab} params={m.nparams():,} | val inicial={v0:.3f} final={v1:.3f} teste={t1:.3f} | ln(V)={base:.3f} | portão numérico: {'PASSA' if gate_num else 'FALHA'}")
    print(f"  TEST n={len(te)}: acerto exato={em:.1%} F1={f1s:.3f} | portão comportamental: {'PASSA' if gate_beh else 'FALHA'} | total {time.time()-t0:.0f}s")

if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--corpus", default="corpus/kn_seed_pt_v1.jsonl"); ap.add_argument("--d", type=int, default=32)
    ap.add_argument("--f", type=int, default=64); ap.add_argument("--layers", type=int, default=2)
    ap.add_argument("--merges", type=int, default=192); ap.add_argument("--epochs", type=int, default=50)
    ap.add_argument("--lr", type=float, default=0.003); ap.add_argument("--batch", type=int, default=8)
    ap.add_argument("--ss-max", type=float, default=0.15, help="maximum scheduled-sampling replacement probability (0..0.5)")
    ap.add_argument("--ss-start", type=float, default=0.25, help="epoch fraction at which scheduled sampling starts (0..0.9)")
    ap.add_argument("--selection-only", action="store_true", help="select hyperparameters with VALIDATION only; do not evaluate TEST")
    ap.add_argument("--check", action="store_true")
    a = ap.parse_args()
    if a.check:
        w, diff = tf_check(); print(f"gradiente TF (pior erro relativo): {w:.2e} | |perda TF - média das perdas por token|: {diff:.2e}"); sys.exit()
    if not 0.0 <= a.ss_max <= 0.5 or not 0.0 <= a.ss_start <= 0.9:
        ap.error("--ss-max must be 0..0.5 and --ss-start must be 0..0.9")
    run_tf(
        a.corpus, a.d, a.f, a.layers, a.merges, a.epochs, a.lr, a.batch,
        selection_only=a.selection_only, sampling_max=a.ss_max, sampling_start=a.ss_start
    )
