# Signy

Carteira Bitcoin Android, **watch-only**, compatível com o [PokeSigner](https://github.com/FelipeCOjeda/PokeSigner)
(assinador em ESP32 via Bluetooth LE). A chave privada nunca está no celular.

## v0.1 (só on-chain)
- Conectar: lê fingerprint e xpub do PokeSigner (SegWit ou Taproot, mainnet/testnet).
- Saldo, receber (QR) e enviar; o PSBT é assinado na placa (revisão ◀ ▶ ✖ e código de 6 dígitos).
- Transmissão por Internet (padrão) ou Tor.

### v0.1.1

- Com PokeSigner 0.9.7 ou posterior no ESP32-S3, usa leitura TX autenticada após detectar `PSREAD1`. As respostas, o progresso e a PSBT assinada usam o mesmo enquadramento do protocolo.
- Valida a conexão com PING antes de enviar qualquer PSBT. Se a configuração GATT falhar em um aparelho pareado, fecha a sessão e tenta novamente sem renegociar MTU. O pedido de assinatura é enviado uma única vez.
- Os firmwares anteriores continuam usando notificações.

## Próximos passos
- Lightning via Spark.
- Identidade visual (Press Start 2P / Inter) e telas conforme o layout.

Segurança e modelo de ameaças: veja [SECURITY.md](SECURITY.md).

Licença: [MIT](LICENSE).
