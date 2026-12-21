# KN Lab: corpus semente e simulador do KN-004

Ferramentas em Python (só `numpy`) para responder, em minutos e sem compilar Kotlin: **este corpus e esta
configuração passam nos portões do KN-004?** Nada aqui entra no app; é a bancada de experimento.

## Arquivos

| Arquivo | Função |
|---|---|
| `gen_corpus.py` | Gera o corpus semente no contrato JSONL de 7 campos (48 intenções, 768 exemplos). Saída determinística |
| `sim_kn004.py` | Modelo KN-004 em numpy + BPE + treino **antigo** (um passo por token) + portões. `--check` confere a retropropagação |
| `sim_tf.py` | Mesmo modelo com teacher forcing. Aceita `--batch`, `--no-schedule`, `--epochs`, `--merges`. `--check` prova a equivalência com o treino por token |
| `generalization_check.py` | Mede o que o corpus ensina de verdade (frases já vistas x nunca vistas x assunto novo) |

## Como rodar (Termux, Codespaces ou qualquer Linux)

```bash
pkg install python python-numpy    # Termux. Em outros sistemas: pip install numpy
cd tools/kn-lab
python3 gen_corpus.py corpus/kn_seed_pt_v1.jsonl
sha256sum corpus/kn_seed_pt_v1.jsonl   # esperado: fd768ba7f2d7c766a44aaa4c1fdee8c4278512df2791e4f24c4aa6a121e91413
python3 sim_kn004.py --check           # gradiente confere
python3 sim_tf.py --check              # equivalência com o treino por token
python3 sim_tf.py --batch 1 --epochs 6 --merges 384 --lr 0.006               # receita do PR de agenda de taxa, ~15 s
python3 sim_tf.py --batch 1 --no-schedule --epochs 20 --merges 192           # como o PR #35 (taxa constante), ~65 s
python3 generalization_check.py 50                                            # ~75 s
```

O arquivo `corpus/kn_seed_pt_v1.jsonl` tem 312.831 bytes e pode ser importado pelo menu "+" do app (treino local).
Se o hash não bater, o gerador foi alterado. Os tempos foram medidos em CPU de servidor; no celular, esperar mais.

## Resultados medidos (simulador, CPU, semente fixa)

Modelo padrão do KN-004 (`d=32, f=64, 2 camadas, 4 cabeças`, contexto 256). Corpus: 603 treino, 83 validação, 82 teste.
O orçamento do app conta **tokens-alvo** (100 mil). Com 192 merges são 20.627 tokens por época; com 384, 15.4 mil.

| Receita | Passo | Épocas | Orçamento usado | Acerto exato (TEST) | F1 | Portão |
|---|---|---|---|---|---|---|
| Antigo: um passo por token, 64 merges | token | 1 | 27 mil | 0% | 0,05 | falha |
| Teacher forcing, taxa **constante** (como o PR #35) | exemplo | 3 | 62 mil | 4,9% | 0,17 | falha |
| idem | exemplo | 5 | 103 mil | 13,4% | 0,28 | falha |
| idem, lr 0,01 / merges 512 | exemplo | 6 | 80 mil | 39,0% | 0,52 | falha |
| idem | exemplo | 20 | 413 mil | 39,0% | 0,57 | falha |
| Teacher forcing, lote 4, taxa constante | lote | 20 | 413 mil | 48,8% | 0,67 | falha |
| **Taxa com aquecimento + queda em cosseno**, um passo por exemplo | exemplo | 4 (192 merges) | 83 mil | 72,0% | 0,74 | passa |
| idem | exemplo | 5 (192 merges) | 103 mil | 86,6% | 0,88 | passa |
| idem, lr 0,003 | exemplo | 6 (384 merges) | 92 mil | 87,8% | 0,885 | passa |
| **idem, lr 0,006 (perfil `seedCorpusProfile`)** | exemplo | 6 (384 merges) | 92 mil | **93,9%** | 0,942 | **passa** |
| idem | exemplo | 20 (192 merges) | 413 mil | 98,8% | 0,988 | passa |
| Lote 8 + aquecimento e queda | lote | 20 | 413 mil | 95,1% | 0,955 | passa |

O que isso diz:

1. **A agenda de taxa é a mudança que decide.** No mesmo número de épocas (20, um passo por exemplo), taxa constante
   dá 39% e aquecimento + queda dá 98,8%. O lote é secundário.
2. A agenda de taxa passa **dentro do orçamento atual de 100 mil tokens-alvo**: o perfil de 6 épocas e 384 merges usa
   ~92 mil. Não é preciso mexer no teto de passos.
3. Tempo: 15 s de numpy para o perfil recomendado. O treino antigo levava cerca de 3 minutos por época.

Verificações do simulador: o gradiente analítico bate com diferenças finitas (erro relativo 7,7e-08 no treino por token
e 1,5e-09 no teacher forcing), e a perda de uma passada é **idêntica** à média das perdas por token (diferença 0,0).
O teacher forcing não muda a matemática; muda só o custo.

## O que isso NÃO prova (leia antes de comemorar)

`generalization_check.py` separa três coisas:

| Teste | Acerto exato |
|---|---|
| Paráfrases de frases-base **já vistas** (com palavras extras) | 94,4% |
| Frase-base **nunca vista** no treino | **2,9%** (7,3% com 140 mil parâmetros) |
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
- A receita "como o PR #35" é a minha leitura da descrição e dos testes do PR e do pipeline dessa branch (um passo por
  janela de resposta, épocas embaralhadas, taxa constante). **Nada foi compilado nem executado em Kotlin.**
- Texto do corpus: escrito para o projeto a pedido do proprietário. A declaração de direitos
  (`OWNER_CREATED`, `owner-created`) é do proprietário e deve ser confirmada por ele.
