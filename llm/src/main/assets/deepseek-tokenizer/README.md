# DeepSeek V4.1 Flash input tokenizer

`flash-1017.bin` contains the text tokenizer data from the pinned DeepSeek V4.1 Flash release. The adjacent `LICENSE` is the upstream MIT license. The app uses the asset locally for input capacity checks. [Upstream release](https://huggingface.co/deepseek-ai/DeepSeek-V4.1-Flash-1017/tree/08c8657f02291e11b6f6b63e0e16014f8e748518)

- The upstream `tokenizer.json` has SHA-256 `c90dfa01249db1be4245780a052ede752e1361c612ac6d08e2bdada7d599476b`.
- The compact binary has SHA-256 `534a35642e1b6bb14c0d52f648040c4ed731734d03534bd7e1388802413f462b`.
- The public model config specifies a 1,048,576 token context window. The client supplies the separate output allowance and uses the provider's capacity response if server-side framing differs. [Model config](https://huggingface.co/deepseek-ai/DeepSeek-V4.1-Flash-1017/blob/08c8657f02291e11b6f6b63e0e16014f8e748518/config.json)

The binary starts with `DSB1` followed by 256 vocabulary IDs for the tokenizer's byte alphabet in ascending byte order. The merge section starts with the number of entries, followed by the left ID, right ID, original zero-based rank and merged ID for each rule. The entries are sorted by the two input IDs. The two final sections each begin with an entry count and contain the original isolated pretokenizer regex patterns in order, followed by the original added tokens. Numeric fields are unsigned 32-bit big-endian values, except for the 16-bit big-endian byte length preceding each UTF-8 string.
