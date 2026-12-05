# Pix em Spring Boot: do checkout à baixa única

[Read the English case study](docs/case-study-en.md)

Demo em Java 21 e Spring Boot com duas entradas para o mesmo processamento de baixa no PostgreSQL. O cenário Asaas reproduz uma confirmação de R$ 49,90. O cenário Mercado Pago cobre a criação idempotente de uma cobrança Pix de R$ 50 pela Orders API, a confirmação por webhook assinado ou conciliação, a retentativa e a baixa única.

**Mercado Pago homologado no sandbox oficial em 05/12/2026.** A Orders API criou uma cobrança Pix de teste de R$ 50,00 e confirmou o pagamento por consulta autenticada. Após o rollback da primeira tentativa, a retentativa registrou uma única baixa no PostgreSQL. Três reenvios assinados pelo script local foram reconhecidos como duplicados. A suíte automatizada usa um servidor HTTP local e também verifica concorrência e repetição do POST após uma falha na resposta.

[Relatório de diagnóstico](docs/diagnostico-exemplo.md) · [Evidência Asaas](docs/evidencia-execucao-local.md) · [Mercado Pago: evidência e homologação](docs/mercado-pago-sandbox.md) · [PDF do portfólio](docs/portfolio-webhooks-pix.pdf) · [GitHub Actions](https://github.com/PedroOliveira15/pix-webhook-demo/actions/workflows/verify.yml)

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

## Checkout Pix do Mercado Pago

Para reproduzir o teste de ponta a ponta com o servidor HTTP local, PostgreSQL e uma falha transacional, execute:

```powershell
mvn -B -ntp "-Dtest=MercadoPagoPixTest" test
```

O roteiro de [homologação no sandbox oficial](docs/mercado-pago-sandbox.md) mostra como habilitar a integração, usar o Access Token de **Teste** e executar o script de homologação. O mesmo roteiro documenta a diferença entre conciliação pela API, webhooks gerados pelo script e webhooks entregues pelo Mercado Pago.
