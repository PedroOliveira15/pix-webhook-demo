# Checkout Pix do Mercado Pago

## Homologação no sandbox oficial

Executada em **05/12/2026, às 02h39 de Brasília**, com Checkout Transparente via Orders API no ambiente **Teste** do Mercado Pago e PostgreSQL 17.12 local. A cobrança Pix de teste de **R$ 50,00** foi criada com status `action_required`. Uma consulta autenticada à Orders API confirmou a aprovação e enfileirou a baixa.

| Etapa | Resultado observado |
|---|---|
| Primeira tentativa de baixa | A falha proposital reverteu a transação. O pedido ficou `PENDING`, com zero baixas, e o evento passou a `RETRY_SCHEDULED`. |
| Retentativa automática | O evento terminou em duas tentativas. O pedido chegou a `PAID`, com uma baixa. |
| Criação repetida com o mesmo pedido local | O script recebeu o mesmo ID de order, consultado na Orders API. |
| Três reenvios assinados localmente | Os três foram classificados como `DUPLICATE`. O pedido permaneceu com uma baixa. |

Trecho do registro da execução, com os identificadores omitidos:

```text
Order da API consultada: [ID suprimido] | status inicial: action_required | valor solicitado: 5000 centavos
Origem da confirmação: consulta autenticada à Orders API.
Após rollback: PENDING | 0 baixas | evento RETRY_SCHEDULED, 1 tentativa.
Criação repetida: mesmo ID da Orders API.
Reenvios assinados pelo script: 3 duplicados reconhecidos. Origem dos reenvios: local.
Resultado: PAID | 1 baixa | 2 tentativas.
Homologação concluída.
```

A comprovação do sandbox cobre a criação e a confirmação pela API oficial. Os reenvios foram gerados pelo script com uma chave local, passaram pelo endpoint de webhook e consultaram a order na API oficial. A entrega de webhooks pelo próprio Mercado Pago via HTTPS é uma etapa separada, descrita abaixo.

## Evidência dos testes automatizados

A suíte usa Java 21, Spring Boot 4.0.10 e PostgreSQL 17.12 via Testcontainers. A aplicação recebeu requisições HTTP reais e um servidor em loopback simulou a Orders API para exercitar falhas e concorrência de maneira reproduzível.

| Verificação | Resultado observado |
|---|---|
| A primeira resposta de criação se perdeu depois de o simulador registrar a cobrança | Dois POSTs com a mesma chave de idempotência retornaram uma única order do provedor. Um pedido local com a mesma chave e valor diferente recebeu HTTP 409. |
| A consulta autenticada encontrou um Pix aguardando transferência | A aplicação manteve o pedido pendente. |
| Dez webhooks assinados chegaram simultaneamente depois da confirmação | Um evento foi aceito e nove foram reconhecidos como duplicados. |
| A primeira baixa falhou após o INSERT | A transação reverteu. O pedido ficou `PENDING` com zero baixas e o evento passou a `RETRY_SCHEDULED`. |
| A retentativa, um novo webhook e uma nova conciliação chegaram | O evento fechou em duas tentativas. O banco retornou `PAID\|1\|5000` para estado, quantidade de baixas e valor em centavos. |
| Assinatura incorreta ou pagamento de valor divergente | A aplicação respondeu com HTTP 401 ou 502, respectivamente, e manteve zero baixas. |

```text
MercadoPagoPixTest: 3 testes, 0 falhas
PixWebhookTest:    4 testes, 0 falhas
mvn -B -ntp verify: BUILD SUCCESS
PostgreSQL: PAID|1|5000
```

## Caminho da cobrança

1. `PUT /demo/mercado-pago/orders/{uuid}` reserva o pedido no banco. A mesma UUID identifica a requisição local, a referência externa e a chave de idempotência na Orders API. Um retry após a perda da resposta repete a mesma chave e os mesmos dados.
2. A Orders API registra um Pix com valor no formato decimal. O cenário de teste usa `payer.first_name=APRO` para a aprovação simulada descrita pelo Mercado Pago.
3. `POST /webhooks/mercado-pago` valida a assinatura HMAC do identificador da order e a requisição. A aplicação consulta a order pela API autenticada, confirma a referência local, o método Pix, os estados da order e do pagamento e os valores esperados. Uma conciliação local usa a mesma verificação.
4. A confirmação validada entra na fila com um ID estável por order. A baixa e a atualização do pedido compartilham a transação do worker. A chave primária da baixa aceita uma linha por pedido.

## Rodar no sandbox oficial

1. No [Mercado Pago Developers](https://www.mercadopago.com.br/developers/panel/app), crie uma aplicação de **Checkout Transparente com Orders API**. Selecione **Teste** em Integrações e copie o **Access Token** da seção Credenciais. Os tokens de teste e de produção podem ter o mesmo prefixo, então confirme o ambiente no painel.
2. No PowerShell 7, na raiz do projeto, suba o PostgreSQL e a aplicação. Digite o token apenas no prompt mascarado. A variável fica na sessão local.

```powershell
docker compose up -d --wait
$env:MERCADO_PAGO_ENABLED = 'true'
$env:MERCADO_PAGO_TEST_ACCESS_TOKEN = Read-Host -Prompt 'Access Token de Teste' -MaskInput
try {
    mvn spring-boot:run
} finally {
    Remove-Item Env:MERCADO_PAGO_TEST_ACCESS_TOKEN
}
```

3. Em outro PowerShell 7, execute o roteiro. Ele cria a cobrança de R$ 50, aguarda confirmação pela API, verifica a falha proposital, confirma a retentativa e repete a criação e a conciliação. Se uma tentativa de criação falhar, informe a UUID da mesma tentativa em `-OrderId` para preservar a chave do POST. Cada demonstração completa usa uma UUID nova.

```powershell
.\scripts\homologar-mercado-pago.ps1
```

### Receber webhooks do ambiente de teste

Use uma URL HTTPS que encaminhe **somente** `POST /webhooks/mercado-pago` ao projeto. No painel da aplicação, em **Teste**, configure o tópico **Order (Mercado Pago)** e informe a chave de assinatura ao Spring por `MERCADO_PAGO_WEBHOOK_SECRET`. Mantenha a aplicação e os endpoints `/demo` locais. Rode `.\scripts\homologar-mercado-pago.ps1 -WaitForProviderWebhook` para aguardar a primeira entrega. Depois confira o envio e faça o reenvio pelo painel.

Para acionar reenvios locais assinados pelo próprio script, configure a mesma `MERCADO_PAGO_WEBHOOK_SECRET` na aplicação e na sessão que executa o script. O relatório distingue esses reenvios locais das notificações que chegaram pelo provedor.

[Criar aplicação e obter credenciais](https://www.mercadopago.com.br/developers/pt/docs/checkout-api-orders/create-application) · [Teste de compra Pix](https://www.mercadopago.com.br/developers/pt/docs/checkout-api-orders/integration-test/pix) · [Webhooks de Orders](https://www.mercadopago.com.br/developers/pt/docs/checkout-api-orders/notifications)
