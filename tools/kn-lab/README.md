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
python3 sim_tf.py --epochs 20 --merges 192                                # lote 8 + agenda de taxa, ~40 s
python3 sim_tf.py --batch 1 --no-schedule --epochs 20 --merges 192        # como o PR #35, ~65 s
python3 generalization_check.py 50                                        # ~75 s
```

O arquivo `corpus/kn_seed_pt_v1.jsonl` tem 312.831 bytes e pode ser importado pelo menu "+" do app (treino local).
Se o hash não bater, o gerador foi alterado. Os tempos foram medidos em CPU de servidor; no celular, esperar mais.

## Resultados medidos (simulador, CPU, semente fixa)

Modelo padrão do KN-004 (`d=32, f=64, 2 camadas, 4 cabeças`, contexto 256). Corpus: 603 treino, 83 validação, 82 teste.
Cada época tem 20.627 tokens-alvo (com 192 merges).

| Receita de treino | Épocas | Acerto exato (TEST) | F1 | Portão comportamental |
|---|---|---|---|---|
| Antigo: um passo por token, 64 merges | 1 | 0% | 0,05 | falha |
| Teacher forcing, **um passo por exemplo, taxa constante** (como o PR #35) | 3 | 4,9% | 0,17 | falha |
| idem | 5 | 13,4% | 0,28 | falha |
| idem | 20 | 39,0% | 0,57 | falha |
| Teacher forcing, **lote 8 + aquecimento e queda da taxa** | 20 | **95,1%** | 0,955 | **passa** |
| idem | 30 | 95,1% | 0,957 | passa |
| idem | 50 | 96,3% | 0,963 | passa |

O que isso diz:

1. O teacher forcing sozinho não basta. **Lote e agenda de taxa pesam tanto quanto**: no mesmo número de épocas, 39% contra 95%.
2. O orçamento de passos do app (100 mil, contado em **tokens-alvo**) comporta só cerca de 4,8 épocas com este corpus,
   exatamente onde a receita sem lote ainda reprova (13%). O orçamento precisa contar passos do otimizador ou subir para
   pelo menos 420 mil.
3. Tempo: a receita completa passa em ~40 s de numpy (20 épocas). O treino antigo levava cerca de 3 minutos por época.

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
- A receita "como o PR #35" é a minha leitura da descrição e dos testes do PR (um passo por janela de resposta,
  épocas embaralhadas, taxa constante). Eu não li o código Kotlin do PR por inteiro e **nada foi compilado**.
- Texto do corpus: escrito para o projeto a pedido do proprietário. A declaração de direitos
  (`OWNER_CREATED`, `owner-created`) é do proprietário e deve ser confirmada por ele.
