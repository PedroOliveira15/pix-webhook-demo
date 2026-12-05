# Diagnóstico de pagamento Pix com pedido pendente

**Amostra de portfólio · Caso simulado · 5 de dezembro de 2026**

## Resumo

Um pagamento Pix fictício de R$ 49,90 foi confirmado pelo webhook, mas o pedido permanecia pendente. A aplicação respondeu `HTTP 200` após salvar o evento. A falha foi reproduzida no processamento em segundo plano, depois de tentar registrar a baixa e antes de confirmar a transação. A transação reverteu e a baixa ficou em zero. A segunda tentativa marcou o pedido como pago e gravou exatamente uma baixa.

## Escopo e evidências

A análise acompanhou um fluxo de pagamento do webhook, em formato Asaas, até a alteração do pedido. As evidências foram obtidas por chamadas HTTP à aplicação e por consulta direta ao PostgreSQL local.

| Passo observado | Evidência | Estado do pedido |
|---|---|---|
| Confirmação do Pix | O webhook respondeu `HTTP 200` e retornou `ACCEPTED`. | `PENDING`, 0 baixas |
| Falha na primeira tentativa | Evento em `RETRY_SCHEDULED`, tentativa 1, código `SIMULATED_FAILURE_AFTER_POSTING`. | `PENDING`, 0 baixas |
| Reenvio enquanto o evento aguardava a retentativa | `HTTP 200` e `DUPLICATE` para o mesmo ID de evento. | `PENDING`, 0 baixas |
| Retentativa automática | Evento em `PROCESSED`, tentativa 2. | `PAID`, 1 baixa |
| Reenvio depois do pagamento | `HTTP 200` e `DUPLICATE` para o mesmo ID. Um novo evento para o mesmo pagamento também foi processado. | `PAID`, 1 baixa de 4.990 centavos |

## Causa e correção demonstrada

O `HTTP 200` confirma que a notificação foi armazenada. O processamento que altera o pedido acontece depois e pode falhar. Na reprodução, a falha simulada ocorreu depois da tentativa de gravar a baixa. O rollback desfez a baixa e a mudança do pedido. O evento persistido permitiu registrar a falha e agendar uma nova tentativa.

- **Retentativa.** Na segunda tentativa, a baixa, o estado `PAID` e o encerramento do evento foram gravados na mesma transação.
- **Reenvio do mesmo evento.** Uma chave única no ID da notificação impede novo processamento daquele evento.
- **Novo evento para o mesmo pagamento.** O worker bloqueia o pedido durante a transação e verifica seu estado. A tabela de baixas também permite um único registro por pedido.
- **Valor divergente.** O evento vai para revisão e o pedido fica pendente, com zero baixas.

## Critérios de aceite e verificação

O script PowerShell documentado no README executa a sequência completa. A consulta SQL de conferência retornou `PAID | 1 | 4990` para o pedido da demonstração. `mvn verify` concluiu **quatro testes de integração** com Spring Boot e PostgreSQL real via Testcontainers. O teste concorrente enviou dez webhooks para o mesmo pagamento. Foram aceitos dois IDs de evento, oito entregas foram reconhecidas como duplicadas e o pedido teve uma única baixa. [Saída do terminal e consulta SQL](evidencia-execucao-local.md)

Em um sistema de cliente, o próximo passo seria aplicar a mesma investigação a uma ocorrência autorizada, cruzando o ID do gateway com o ID do pedido e medindo o tempo entre o recebimento e a baixa. O registro desta demo representa uma **baixa interna em dados fictícios**.

[Referência técnica do Asaas para recebimento e reenvio de webhooks](https://docs.asaas.com/docs/receba-eventos-do-asaas-no-seu-endpoint-de-webhook)
