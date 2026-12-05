# Evidência da execução local

Execução de 5 de dezembro de 2026 no Windows com Java 21, Spring Boot 4.0.10 e PostgreSQL 17. Os IDs e o pagamento de R$ 49,90 são sintéticos.

## Saída do script de demonstração

A saída abaixo foi capturada de `scripts/demonstrar.ps1`. O script consulta a contagem de baixas antes da retentativa, depois dela e após os reenvios.

```text
1. Pedido 0add278b-d7bf-4973-b0a0-e924695b0b63 criado por R$ 49,90. PENDING, 0 baixas.
2. Pix confirmado no webhook evt_demo_e8b5e274-3f4c-4d5b-ba1c-481ee0ff92a9. HTTP 200, ACCEPTED.
3. Tentativa 1 revertida (SIMULATED_FAILURE_AFTER_POSTING). PENDING, 0 baixas.
4. Reenvio do mesmo evento enquanto aguarda retentativa. HTTP 200, DUPLICATE.
5. Retentativa automatica na tentativa 2. PAID, 1 baixa.
6. Reenvio do mesmo evento apos o pagamento. HTTP 200, DUPLICATE.
7. Outra notificacao para o mesmo pagamento processada. PAID, 1 baixa.
OK. Pedido pago, 2 tentativas no evento original e exatamente 1 baixa no PostgreSQL.
```

## Conferência direta no banco

A consulta abaixo foi executada no PostgreSQL do Compose ao final da demonstração. Substitua o UUID pelo ID impresso pelo script para conferir uma nova execução.

```sql
SELECT o.status, COUNT(p.order_id) AS baixas, SUM(p.amount_cents) AS total_centavos
FROM purchase_order o
LEFT JOIN payment_posting p USING (order_id)
WHERE o.order_id = '0add278b-d7bf-4973-b0a0-e924695b0b63'
GROUP BY o.status;
```

Saída de `psql` em formato não alinhado, na ordem `status | baixas | total_centavos`.

```text
PAID|1|4990
```

## Testes de integração

```text
Tests run: 4, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

O teste concorrente enviou dez notificações para o mesmo pagamento. A aplicação aceitou dois IDs de evento distintos, identificou oito reenvios e gravou **uma única baixa**. Os demais testes verificam o rollback e a retentativa, a divergência de valor e a rejeição antes da gravação quando o token é inválido.

[Relatório de diagnóstico](diagnostico-exemplo.md) · [Instruções para reproduzir](../README.md#rodar-no-windows)
