#!/usr/bin/env python3
"""Mede o que o corpus semente ENSINA DE VERDADE: acerto em paráfrases já vistas x frases-base nunca vistas x assunto novo.
Uso: python3 generalization_check.py [épocas]   (50 épocas ~ 75 s em CPU)
"""
import sys, time
from sim_tf import *
import gen_corpus

epochs = int(sys.argv[1]) if len(sys.argv) > 1 else 50
rows = load("corpus/kn_seed_pt_v1.jsonl")
cores = {iid: phr for iid, phr, _ in gen_corpus.INTENTS}
def iid_of(r): return r["id"].rsplit("-", 1)[0]
def core_of(r):
    text = r["prompt"][len("Pergunta: "):-len(" Resposta:")]
    return max((c for c in cores[iid_of(r)] if c in text), key=len)
hold = {iid: phr[-1] for iid, phr, _ in gen_corpus.INTENTS if len(phr) >= 4}
unseen = [r for r in rows if iid_of(r) in hold and core_of(r) == hold[iid_of(r)]]
rest = [r for r in rows if r not in unseen]
tr = [r for r in rest if r["split"] == "TRAIN"]; seen_test = [r for r in rest if r["split"] == "TEST"]
print(f"treino={len(tr)} | TEST paráfrases de frases vistas={len(seen_test)} | TEST frase-base NUNCA vista={len(unseen)}", flush=True)
t0 = time.time(); m, tok = fit(tr, 32, 64, 2, 192, epochs)
print(f"treinado em {time.time()-t0:.0f}s | params={m.nparams():,}")
em, f = evaluate(m, tok, seen_test); print(f"  frases já vistas (com palavras extras): acerto exato {em:.1%}  F1 {f:.3f}")
em, f = evaluate(m, tok, unseen);    print(f"  frase-base NUNCA vista no treino:       acerto exato {em:.1%}  F1 {f:.3f}")
for q in ["qual é a capital da França", "escreve um poema sobre o mar"]:
    print(f"  fora do assunto: {q!r} -> {decode_greedy(m, tok, tok.encode('Pergunta: ' + q + ' Resposta:'), 256)[:60]!r}")
