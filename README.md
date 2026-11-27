# Signy

Carteira Bitcoin Android, **watch-only**, compatível com o [PokeSigner](https://github.com/FelipeCOjeda/PokeSigner)
(assinador em ESP32 via Bluetooth LE). A chave privada nunca está no celular.

## v0.1 (só on-chain)
- Conectar: lê fingerprint e xpub do PokeSigner (SegWit ou Taproot, mainnet/testnet).
- Saldo, receber (QR) e enviar; o PSBT é assinado na placa (revisão ◀ ▶ ✖ e código de 6 dígitos).
- Transmissão por Internet (padrão) ou Tor.

## Próximos passos
- Lightning via Spark.
- Identidade visual (Press Start 2P / Inter) e telas conforme o layout.

Segurança e modelo de ameaças: veja [SECURITY.md](SECURITY.md).

Licença: [MIT](LICENSE).
