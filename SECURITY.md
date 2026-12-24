# Segurança do Signy

O Signy é uma carteira Bitcoin **watch-only** para Android. A chave privada fica só no
PokeSigner (ESP32); o celular nunca a vê. Este documento diz o que isso protege e o que não protege.

## O que o app guarda
- Fingerprint e xpub da conta (chave **pública**) e os próximos índices, em `SharedPreferences`
  (`signy_wallet`). `allowBackup=false`: não entra em backup do Android.
- Nenhuma seed, nenhuma chave privada, nenhuma senha.

## O que o app faz antes de assinar
1. Monta o PSBT localmente a partir de um scan completo da conta (nunca de saldo em cache).
2. Confere o valor de cada UTXO contra a transação de origem (`UtxoValueVerifier`), contra taxa inflada.
3. Mostra uma tela de revisão (destino em blocos, valor, taxa e avisos). A aprovação real acontece
   na placa, com código de 6 dígitos ou botão físico.
4. Depois de assinada, recalcula o txid e **só transmite se for exatamente a transação pedida**.

## Modelo de ameaças
| Ameaça | Situação |
|---|---|
| Celular comprometido (malware) | Pode mostrar um destino falso na tela do app. **A defesa é conferir destino e valor na telinha do PokeSigner**: ela é a fonte de verdade. Sem essa conferência, o PokeSigner perde o sentido. |
| Troca de endereço (address poisoning, typo) | Mitigação: revisão em blocos de 4 caracteres e conferência na placa. Não há lista de contatos nem verificação automática. |
| Espionagem do BLE | Pareamento LE Secure Connections com MITM e código de 6 dígitos mostrado na placa. Um PSBT não contém segredos, mas revela endereços e valores. |
| Servidor de saldo/explorer malicioso | Pode mentir sobre saldo e UTXOs. Valores de UTXO são verificados contra a tx de origem antes de assinar; a placa também confere o que assina. Não pode roubar fundos. |
| Privacidade de rede | O servidor consultado vê seus endereços e seu IP. Tor está disponível para transmitir (Orbot necessário); consultas de saldo usam o servidor configurado. |
| Taxas de rede | As taxas (rápida/média/lenta) vêm de servidores Electrum — o seu nó, se configurado, ou a mediana de até 3 servidores públicos. Esses servidores só veem a consulta de taxa, não seus endereços. Um servidor mentiroso poderia sugerir taxa alta; a revisão mostra a taxa em sat/vB antes de assinar e a placa mostra a taxa total. |
| Cotação (dólar/real) | Só para exibir o saldo: consulta CoinGecko (reserva: Blockchain.info) e esses serviços veem o seu IP, nunca endereços nem a xpub. Não entra em nenhuma transação; falhar só esconde a conversão. |
| Captura de tela | `FLAG_SECURE` ativo em builds release: sem screenshots e sem miniatura em "recentes". Builds debug (APK de teste) permitem captura, para revisar o layout. |
| Área de transferência | "Copiar endereço" e "Copiar txid" usam a área de transferência comum; outros apps podem lê-la. |
| Perda do PokeSigner | Os fundos dependem da seed da placa. O Signy não tem backup da chave. Guarde a seed do PokeSigner offline. |

## Limites conhecidos (v0.1)
- Teste ponta a ponta com a placa real já foi realizado com sucesso: pareamento,
  revisão na tela, aprovação e transmissão funcionaram como esperado.
- Ainda não há suíte automatizada de fluxo completo com placa simulada; os testes
  atuais cobrem a finalização de PSBT.
- Processo morto pelo Android durante o envio perde o envio em andamento (a conexão BLE cairia de qualquer forma).
- Somente on-chain. Lightning (Spark) virá depois e será **hot wallet** (chave no celular):
  ficará separada e identificada na interface, pois não herda a garantia "a chave nunca sai da placa".

## Reportar uma vulnerabilidade
Abra um aviso privado de segurança no repositório (GitHub → Security → Report a vulnerability)
ou contate o mantenedor diretamente. Não publique detalhes antes de uma correção.
