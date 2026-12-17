# Model benchmark (2026-12-08)

Speed and effective context for the hosted (OpenRouter) and local (Ollama, RTX 4070 Laptop 8 GB)
models this project has used or considered. The speed figures are the median over 5 runs with a
500-token output budget; the 29.5K input column is a synthetic Spanish contract-like prompt. The
context figure is the largest needle-in-a-haystack size where the planted fact was found at all three
depths (10/50/90 %). The quality gate (T12) results are single runs on the 20-finding golden set.
All runs were on one evening, so provider load at other times may differ.

**The T12 column is gate method v1** (raw model quotes). Since 2026-12-17 the gate uses method v2
(quotes verified by code first), and v2 results are not comparable with these: see
[LLM_PROVIDERS.md](LLM_PROVIDERS.md).

| Model | TTFT s | tok/s | Total s for 500 tok (p95) | Effective context | $ per 30K-in call | T12 gate (recall, s/contract) |
|---|---|---|---|---|---|---|
| openai/gpt-5.6-luna | 1.7 | 99–130 | 6.7 (7.4) | 128K | 0.007 | pass (19/20, 18 s) |
| anthropic/claude-sonnet-5 | 1.5 | 84 | 7.6 (8.1) | ≥16K (larger cells not run) | 0.093 | pass (20/20, 83–92 s) |
| anthropic/claude-sonnet-5.5 | 3.0¹ | 127–137 | 6.7 (7.1) | ≥64K | 0.093 | not run |
| anthropic/claude-haiku-5.5 | n/a² | ≥120 | 4.2 (4.8) | 128K | 0.005 | fail (20/20, 1 bad quote, 40 s) |
| deepseek/deepseek-v4-flash | 2.3 | 187–250 | 5.0 (6.3) | 128K | 0.002 | not run |
| nvidia/nemotron-3-ultra-550b:free | 2.4 | 31 | 18.9 (63.7) | 128K | 0 | fail (~85 s) |
| qwen2.5-coder:7b (local) | 10.0 | 25–52 | 29.6 (30.0) | 16K³ | 0 | fail (10/20, 20 s) |
| qwen3.5:9b (local) | 22.5 | 28–36 | 36.5 (38.3) | 64K (170 s/query) | 0 | fail (15/20, 173 s) |

¹ Reasons by default before answering. ² Reasoning is not streamed, so TTFT is not observable.
³ Ollama silently truncated longer prompts to 16,384 tokens, dropping the start of the text.
The same text is ~44K tokens for Anthropic models, ~30K for DeepSeek/Nemotron and ~25K for Luna, which
shifts real cost beyond list prices.
