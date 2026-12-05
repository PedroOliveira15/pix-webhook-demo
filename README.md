# Pix confirmado, pedido pendente

Demo de diagnóstico de pagamentos em Java 21 e Spring Boot. Um Pix simulado de R$ 49,90 é confirmado, o primeiro processamento falha e o pedido continua pendente. A retentativa e os reenvios são verificados contra uma contagem de baixas persistidas no PostgreSQL.

**Resultado verificado no PostgreSQL:** `PENDING` com zero baixas após a falha, `PAID` com uma baixa após a retentativa e uma baixa após os reenvios. O valor final registrado foi de 4.990 centavos.

[Relatório de diagnóstico](docs/diagnostico-exemplo.md) · [Evidência do terminal e do PostgreSQL](docs/evidencia-execucao-local.md) · [Execuções no GitHub Actions](https://github.com/PedroOliveira15/pix-webhook-demo/actions/workflows/verify.yml)

## Rodar no Windows

Pré-requisitos: Java 21, Maven 3.9 ou posterior, PowerShell e Docker com Compose. Abra o PowerShell na raiz do projeto e rode:

```powershell
docker compose up -d --wait
mvn spring-boot:run
```

Com a aplicação em execução, abra outro PowerShell na raiz do projeto:

```powershell
.\scripts\demonstrar.ps1
```

O script cria um pedido novo a cada execução. Ele confirma `PENDING` com zero baixas após o rollback, provoca reenvios e verifica `PAID` com uma baixa. O worker agenda a segunda tentativa automaticamente, com espera de oito segundos na configuração padrão para dar tempo de observar o estado intermediário.

A aplicação escuta em `127.0.0.1:8088` e o PostgreSQL em `127.0.0.1:55432`. O arquivo de configuração contém apenas parâmetros da demo local. O script usa o token fictício padrão ou a variável `PIX_WEBHOOK_TOKEN` se ela estiver definida. Para usar outra porta, defina `PIX_DEMO_PORT` antes de iniciar o Spring e informe `-BaseUrl` ao script. Os endpoints `/demo` criam e consultam dados simulados e destinam-se ao uso local.

Para parar, encerre o Spring com `Ctrl+C` e rode `docker compose down`. O volume e os pedidos de teste são preservados.

## Prova automatizada

```powershell
mvn verify
```

Os testes fazem chamadas HTTP reais à aplicação e usam um PostgreSQL isolado via Testcontainers. O Docker deve estar ativo. O contêiner dos testes é independente do banco do Compose.

O GitHub Actions roda os testes e repete a demonstração HTTP com o PostgreSQL do Compose. O passo **Reproduzir a baixa única** exibe a transição de estados no log.

| Caso | Resultado verificado |
|---|---|
| Falha depois da primeira tentativa de baixa | A transação reverte, o pedido fica `PENDING` com zero baixas e a retentativa é agendada. |
| Retentativa e reenvio antes e depois da baixa | O evento original termina em duas tentativas. O pedido termina `PAID` com uma baixa. |
| Dez entregas HTTP concorrentes | Dois IDs de evento são aceitos, oito reenvios são reconhecidos e o pagamento gera uma baixa. |
| Valor divergente ou token inválido | Valor divergente fica para revisão com zero baixas. Token inválido é rejeitado antes de gravar o evento. |

## Como o fluxo se protege de duplicidades

1. `POST /webhooks/asaas` valida o token e grava o evento antes de responder `HTTP 200`. A chave primária do evento absorve reenvios do mesmo ID.
2. O worker bloqueia o evento e o pedido durante o processamento. A atualização do pedido, o registro de baixa e a conclusão do evento ficam na mesma transação. A chave primária da baixa é o ID do pedido.
3. Uma falha temporária reverte o processamento tentado, conserva o evento e registra a próxima tentativa. Um novo ID de evento para o mesmo pagamento encontra o pedido pago e termina sem gerar outra baixa.

O cenário é local e sintético. Ele simula a confirmação já emitida pelo gateway e registra a baixa dentro da aplicação. [Guia de recebimento de webhooks Asaas](https://docs.asaas.com/docs/receba-eventos-do-asaas-no-seu-endpoint-de-webhook)
