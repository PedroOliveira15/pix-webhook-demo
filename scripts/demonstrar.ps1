param(
    [uri]$BaseUrl = 'http://127.0.0.1:8088',
    [string]$WebhookToken = $env:PIX_WEBHOOK_TOKEN
)

$ErrorActionPreference = 'Stop'

if (-not $BaseUrl.IsLoopback -or $BaseUrl.Scheme -ne 'http') {
    throw 'Informe a URL HTTP local da demo.'
}
if (-not $WebhookToken) {
    $WebhookToken = 'pix-webhook-demo-token-local-only-2026'
}

$origin = $BaseUrl.AbsoluteUri.TrimEnd('/')
$headers = @{ 'asaas-access-token' = $WebhookToken }

function Send-Notification([string]$EventId, [string]$PaymentId) {
    $body = @{
        id = $EventId
        event = 'PAYMENT_RECEIVED'
        payment = @{ id = $PaymentId; billingType = 'PIX'; value = 49.90 }
    } | ConvertTo-Json -Depth 4

    $response = Invoke-WebRequest -Uri "$origin/webhooks/asaas" -Method Post -ContentType 'application/json' `
        -Headers $headers -Body $body -UseBasicParsing -TimeoutSec 5
    if ($response.StatusCode -ne 200) {
        throw "Esperava HTTP 200. Recebi $($response.StatusCode)."
    }
    return $response.Content | ConvertFrom-Json
}

function Wait-EventStatus([string]$EventId, [string]$Status) {
    $timer = [System.Diagnostics.Stopwatch]::StartNew()
    do {
        $snapshot = Invoke-RestMethod -Uri "$origin/demo/events/$EventId" -TimeoutSec 5
        if ($snapshot.status -eq $Status) {
            return $snapshot
        }
        if ($snapshot.status -in @('FAILED', 'REQUIRES_REVIEW', 'PROCESSED')) {
            throw "Evento $EventId terminou em $($snapshot.status), esperado $Status. Detalhe: $($snapshot.lastError)"
        }
        Start-Sleep -Milliseconds 150
    } while ($timer.Elapsed.TotalSeconds -lt 25)
    throw "Evento $EventId aguardava $Status, estado atual $($snapshot.status)."
}

function Confirm-Order($Order, [string]$Status, [int]$Postings) {
    if ($Order.status -ne $Status -or $Order.postings -ne $Postings) {
        throw "Esperado $Status com $Postings baixa(s); encontrei $($Order.status) com $($Order.postings)."
    }
}

$order = Invoke-RestMethod -Uri "$origin/demo/orders" -Method Post -ContentType 'application/json' `
    -Body '{"expectedCents":4990,"failFirstAttempt":true}' -TimeoutSec 5
$orderUrl = "$origin/demo/orders/$($order.orderId)"
$eventId = "evt_demo_$([guid]::NewGuid())"

Confirm-Order $order 'PENDING' 0
Write-Output "1. Pedido $($order.orderId) criado por R$ 49,90. PENDING, 0 baixas."

$receipt = Send-Notification $eventId $order.paymentId
if ($receipt.result -ne 'ACCEPTED') { throw "Esperado ACCEPTED, encontrei $($receipt.result)." }
Write-Output "2. Pix confirmado no webhook $eventId. HTTP 200, ACCEPTED."

$failed = Wait-EventStatus $eventId 'RETRY_SCHEDULED'
Confirm-Order (Invoke-RestMethod -Uri $orderUrl -TimeoutSec 5) 'PENDING' 0
if ($failed.attempts -ne 1 -or $failed.lastError -ne 'SIMULATED_FAILURE_AFTER_POSTING') {
    throw 'A falha simulada nao foi registrada como esperado.'
}
Write-Output "3. Tentativa $($failed.attempts) revertida ($($failed.lastError)). PENDING, 0 baixas."

$duplicate = Send-Notification $eventId $order.paymentId
if ($duplicate.result -ne 'DUPLICATE') { throw "Esperado DUPLICATE, encontrei $($duplicate.result)." }
Write-Output '4. Reenvio do mesmo evento enquanto aguarda retentativa. HTTP 200, DUPLICATE.'

$retried = Wait-EventStatus $eventId 'PROCESSED'
Confirm-Order (Invoke-RestMethod -Uri $orderUrl -TimeoutSec 5) 'PAID' 1
if ($retried.attempts -ne 2) { throw "Esperava 2 tentativas, encontrei $($retried.attempts)." }
Write-Output '5. Retentativa automatica na tentativa 2. PAID, 1 baixa.'

$duplicate = Send-Notification $eventId $order.paymentId
if ($duplicate.result -ne 'DUPLICATE') { throw "Esperado DUPLICATE, encontrei $($duplicate.result)." }
Write-Output '6. Reenvio do mesmo evento apos o pagamento. HTTP 200, DUPLICATE.'

$secondEventId = "evt_demo_$([guid]::NewGuid())"
$receipt = Send-Notification $secondEventId $order.paymentId
if ($receipt.result -ne 'ACCEPTED') { throw "Esperado ACCEPTED, encontrei $($receipt.result)." }
$null = Wait-EventStatus $secondEventId 'PROCESSED'
Confirm-Order (Invoke-RestMethod -Uri $orderUrl -TimeoutSec 5) 'PAID' 1
Write-Output '7. Outra notificacao para o mesmo pagamento processada. PAID, 1 baixa.'
Write-Output 'OK. Pedido pago, 2 tentativas no evento original e exatamente 1 baixa no PostgreSQL.'
