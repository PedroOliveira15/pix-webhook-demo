#Requires -Version 7.0
param(
    [string]$BaseUrl = "http://127.0.0.1:8088",
    [guid]$OrderId = [guid]::NewGuid(),
    [switch]$WaitForProviderWebhook
)

$ErrorActionPreference = "Stop"
$BaseUrl = $BaseUrl.TrimEnd("/")
$checkoutUrl = "$BaseUrl/demo/mercado-pago/orders/$OrderId"
$body = '{"expectedCents":5000,"failFirstAttempt":true}'
$localOrderUrl = "$BaseUrl/demo/orders/$OrderId"

function Wait-Observation($description, [int]$seconds, [scriptblock]$probe) {
    $timer = [Diagnostics.Stopwatch]::StartNew()
    do {
        $observation = & $probe
        if ($null -ne $observation) { return $observation }
        Start-Sleep -Milliseconds 450
    } while ($timer.Elapsed.TotalSeconds -lt $seconds)
    throw "Tempo esgotado aguardando $description."
}

function Get-DemoEvent([string]$url) {
    $event = Invoke-RestMethod -Uri $url -SkipHttpErrorCheck -StatusCodeVariable responseStatus -TimeoutSec 8
    if ($responseStatus -eq 404) { return $null }
    if ($responseStatus -ne 200) { throw "Consulta do evento retornou HTTP $responseStatus." }
    return $event
}

Write-Output "Pedido local: $OrderId"
$checkout = Invoke-RestMethod -Method Put -Uri $checkoutUrl -ContentType "application/json" -Body $body -TimeoutSec 10
$providerId = $checkout.providerOrderId
$eventUrl = "$BaseUrl/demo/events/mp:confirmed:$providerId"
Write-Output "Order da API consultada: $providerId | status inicial: $($checkout.providerStatus) | valor solicitado: 5000 centavos"

if ($WaitForProviderWebhook) {
    $null = Wait-Observation "a entrega do webhook por HTTPS" 90 { Get-DemoEvent $eventUrl }
    Write-Output "Origem da confirmação: webhook recebido."
} else {
    $timer = [Diagnostics.Stopwatch]::StartNew()
    do {
        $confirmation = Invoke-RestMethod -Method Post -Uri "$checkoutUrl/reconcile" -SkipHttpErrorCheck -StatusCodeVariable providerStatusCode -TimeoutSec 8
        if ($providerStatusCode -eq 200 -and $confirmation.eventId) { break }
        if ($providerStatusCode -ne 200 -and $providerStatusCode -ne 503) {
            throw "Consulta ao provedor retornou HTTP $providerStatusCode."
        }
        Start-Sleep -Seconds 2
    } while ($timer.Elapsed.TotalSeconds -lt 90)
    if (!$confirmation.eventId) { throw "A API consultada não confirmou o Pix." }
    Write-Output "Origem da confirmação: consulta autenticada à Orders API."
}

$retry = Wait-Observation "a retentativa agendada" 10 {
    $event = Get-DemoEvent $eventUrl
    if ($event.status -eq "RETRY_SCHEDULED") { $event }
}
$pending = Invoke-RestMethod -Uri $localOrderUrl
if ($pending.status -ne "PENDING" -or $pending.postings -ne 0 -or $retry.attempts -ne 1) {
    throw "O estado depois do rollback difere de PENDING com zero baixas."
}
Write-Output "Após rollback: PENDING | 0 baixas | evento RETRY_SCHEDULED, $($retry.attempts) tentativa."

$processed = Wait-Observation "o evento processado" 45 {
    $event = Get-DemoEvent $eventUrl
    if ($event.status -eq "PROCESSED") { $event }
}
$again = Invoke-RestMethod -Method Put -Uri $checkoutUrl -ContentType "application/json" -Body $body -TimeoutSec 10
if ($again.providerOrderId -ne $providerId) { throw "A criação repetida retornou outra order." }
Write-Output "Criação repetida: mesmo ID da Orders API."

if ($env:MERCADO_PAGO_WEBHOOK_SECRET) {
    $webhookBody = @{ type = "order"; action = "order.processed"; live_mode = $false; data = @{ id = $providerId } } |
        ConvertTo-Json -Depth 3 -Compress
    $hmac = [Security.Cryptography.HMACSHA256]::new(
        [Text.Encoding]::UTF8.GetBytes($env:MERCADO_PAGO_WEBHOOK_SECRET))
    try {
        foreach ($delivery in 1..3) {
            $requestId = [guid]::NewGuid().ToString()
            $timestamp = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
            $manifest = "id:$($providerId.ToLowerInvariant());request-id:${requestId};ts:${timestamp};"
            $hash = [Convert]::ToHexString($hmac.ComputeHash([Text.Encoding]::UTF8.GetBytes($manifest))).ToLowerInvariant()
            $request = @{
                Method = "Post"
                Uri = "$BaseUrl/webhooks/mercado-pago?data.id=$providerId"
                ContentType = "application/json"
                Body = $webhookBody
                Headers = @{ "x-request-id" = $requestId; "x-signature" = "ts=$timestamp,v1=$hash" }
                TimeoutSec = 10
            }
            $replay = Invoke-RestMethod @request
            if ($replay.result -ne "DUPLICATE") { throw "Reenvio local $delivery deveria ser DUPLICATE." }
        }
    } finally {
        $hmac.Dispose()
    }
    Write-Output "Reenvios assinados pelo script: 3 duplicados reconhecidos. Origem dos reenvios: local."
} else {
    $replay = Invoke-RestMethod -Method Post -Uri "$checkoutUrl/reconcile" -TimeoutSec 10
    if ($replay.result -ne "DUPLICATE") { throw "A conciliação repetida deveria ser DUPLICATE." }
    Write-Output "Conciliação repetida: duplicado reconhecido."
}

$paid = Invoke-RestMethod -Uri $localOrderUrl
if ($paid.status -ne "PAID" -or $paid.postings -ne 1 -or $processed.attempts -ne 2) {
    throw "Resultado diferente de PAID com uma baixa após duas tentativas."
}
Write-Output "Resultado: PAID | 1 baixa | $($processed.attempts) tentativas."
