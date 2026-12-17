# KN Lab: corpus semente e simulador do KN-004

Ferramentas em Python (só `numpy`) para responder, em minutos e sem compilar Kotlin: **este corpus e esta
configuração passam nos portões do KN-004?** Nada aqui entra no app; é a bancada de experimento.

## Arquivos

| Arquivo | Função |
|---|---|
| `gen_corpus.py` | Gera o corpus semente no contrato JSONL de 7 campos (48 intenções, 768 exemplos). Saída determinística |
| `sim_kn004.py` | Modelo KN-004 em numpy + BPE + treino **atual do app** (um passo por token) + portões. `--check` confere a retropropagação |
| `sim_tf.py` | Mesmo modelo com **teacher forcing, mini-lote, épocas embaralhadas e agenda de taxa** (proposta da Fase A). `--check` prova a equivalência com o treino atual |
| `generalization_check.py` | Mede o que o corpus ensina de verdade (frases já vistas x nunca vistas x assunto novo) |

## Como rodar (Termux, Codespaces ou qualquer Linux)

```bash
pkg install python python-numpy    # Termux. Em outros sistemas: pip install numpy
cd tools/kn-lab
python3 gen_corpus.py corpus/kn_seed_pt_v1.jsonl
sha256sum corpus/kn_seed_pt_v1.jsonl   # esperado: fd768ba7f2d7c766a44aaa4c1fdee8c4278512df2791e4f24c4aa6a121e91413
python3 sim_kn004.py --check           # gradiente confere
python3 sim_tf.py --check              # equivalência com o treino atual
python3 sim_tf.py --epochs 50 --merges 192            # ~90 s
python3 generalization_check.py 50                    # ~75 s
```

O arquivo `corpus/kn_seed_pt_v1.jsonl` tem 312.831 bytes e pode ser importado pelo menu "+" do app (treino local).
Se o hash não bater, o gerador foi alterado. Os tempos acima foram medidos em CPU de servidor; no celular, esperar mais.

## Resultados medidos (simulador, CPU, semente fixa)

Modelo padrão do KN-004 (`d=32, f=64, 2 camadas, 4 cabeças`, contexto 256). Corpus: 603 treino, 83 validação, 82 teste.

| Treino | Configuração | Perda val. | Acerto exato (TEST) | F1 | Portões |
|---|---|---|---|---|---|
| Atual do app (1 passo por token) | 64 merges, 1 época (27.395 passos) | 5,82 → 2,57 | **0%** | 0,05 | numérico passa, comportamental **falha** |
| Teacher forcing + lote 8 | 64 merges, 12 épocas | 0,38 | 18% | n/d | comportamental falha |
| Teacher forcing + lote 8 | **192 merges, 50 épocas** | **0,15** | **96,3%** | **0,963** | **os dois passam** |

Tempo: o treino de 50 épocas leva cerca de 90 s em numpy. O treino atual do app leva cerca de 3 minutos por
época no mesmo hardware, então a mesma meta exigiria dezenas de minutos a horas.

Verificações do simulador: o gradiente analítico bate com diferenças finitas (erro relativo 7,7e-08 no treino
atual e 1,5e-09 no teacher forcing), e a perda de uma passada é **idêntica** à média das perdas por token do
treino atual (diferença 0,0). Ou seja, o teacher forcing não muda a matemática; muda só o custo.

## O que isso NÃO prova (leia antes de comemorar)

`generalization_check.py` separa três coisas:

| Teste | Acerto exato |
|---|---|
| Paráfrases de frases-base **já vistas** (com palavras extras) | 94,4% |
| Frase-base **nunca vista** no treino | **2,9%** |
| Assunto fora do corpus (capital da França, poema) | texto sem sentido |

O modelo **decorou 48 intenções**. Ele passa nos portões porque os prompts de TEST são sorteados entre
paráfrases das mesmas intenções. Isso é um roteador de intenções com respostas fixas, **não** compreensão de
linguagem. Para entender frases novas, o modelo precisa de muito mais variedade de texto e de parâmetros
(ver `docs/kellvyn/BRAIN_BRIEF.md`).

## Limites do simulador

- Não é bit a bit idêntico ao Kotlin (inicialização aleatória e desempates do BPE podem diferir). Serve para
  decidir configuração e corpus, não para provar o resultado do app.
- A partição por hash assume a semente `20261120` e a normalização lida no `KellvynJsonlCorpusReader`. Se o
  leitor mudar, os TEST sorteados mudam, mas o resultado em paráfrases tende a se manter.
- O app ainda treina **um passo por token**. Para reproduzir o resultado da linha 3 no celular é preciso
  implementar o teacher forcing em Kotlin (tarefa T3 em `docs/kellvyn/TASKS.md`). Nada disso foi compilado.
- Texto do corpus: escrito para o projeto a pedido do proprietário. A declaração de direitos
  (`OWNER_CREATED`, `owner-created`) é do proprietário e deve ser confirmada por ele.
