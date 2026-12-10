# Driver Assistant

POC Android nativa para ajudar motoristas de aplicativos a analisar a rentabilidade de ofertas. O aplicativo funciona localmente e não aceita nem recusa corridas. As estruturas e ofertas usadas pelos testes são simuladas; a leitura real da Uber ainda depende de validação física.

## Arquitetura

O projeto tem dois módulos Gradle com responsabilidades visíveis:

```text
driver-assistant/
├── app/        Android: telas, AccessibilityService, cartão e preferências locais
└── core/       Java puro: domínio, parsing, cálculo, classificação e testes unitários
```

`app` depende de `core`; `core` não depende do Android. Assim, regras de negócio podem ser testadas na JVM sem abrir uma Activity ou simular serviços do sistema.

```text
AccessibilityService event
  ├─ event source → bounded immutable snapshot → coalescing queue ─┐
  └─ Uber-window poll (350 ms, adaptive backoff) ───────────────────┤
                                                                   ▼
                                                            OfferParser
                                                                 → TripOffer
TripOffer → OfferLifecycleMachine → ProfitabilityCalculator → ClassificationService
                                                        ↘ OverlayController
```

### Pacotes

| Pacote | Responsabilidade |
|---|---|
| `com.driverassistant.accessibility` | Snapshot limitado com texto, descrição, ID, classe, ordem e hierarquia |
| `com.driverassistant.overlay` | Cartão não clicável, não focalizável e com prazo por sessão |
| `com.driverassistant.parser` | Parsing contextual de nós, valores localizados, distâncias, tempos e nota |
| `com.driverassistant.domain` | Oferta, métricas, indicadores e classificações |
| `com.driverassistant.calculator` | Cálculos e estratégias do semáforo, sem Android |
| `com.driverassistant.lifecycle` | Máquina de estados de ofertas e política de duração do cartão, sem Android |
| `com.driverassistant.config` | Limites e preferências locais |
| `com.driverassistant.location` | Ponto reservado para GPS futuro; sem permissão nesta POC |
| `com.driverassistant.service` | Ciclo de vida e eventos do serviço Android |
| `com.driverassistant.repository` | Contrato de repositório para persistência local futura |
| `com.driverassistant.ui` | Tela de diagnóstico e configuração |
| `com.driverassistant.util` | Logs locais redigidos, agrupados e exportáveis |

As configurações usam `SharedPreferences`; o diagnóstico detalhado usa um arquivo JSON Lines privado do app e uma fila de gravação em segundo plano. O contrato `OfferRepository` prepara a evolução para Room/SQLite, mas não há banco instalado nem histórico de corridas.

## Tecnologias

- Java 21 (JDK/toolchain e nível de linguagem)
- Android nativo com layouts XML e Material Components
- Android Gradle Plugin 9.5.0 e Gradle Wrapper 9.6.0
- `compileSdk 37`, `minSdk 29` (Android 10) e `targetSdk 36`
- Google ML Kit Text Recognition `16.0.1`, modelo latino embarcado para OCR local
- JUnit 4 para testes locais do módulo `core`

## Segurança e privacidade

O manifesto final, capacidades do serviço, acesso às janelas, ciclo com monitoramento desligado, dados locais, componentes mesclados e assinatura estão documentados em [SECURITY_PRIVACY.md](SECURITY_PRIVACY.md). A revisão não atribui uma causa ao aviso do Nubank e não altera a identidade do aplicativo para influenciar controles de terceiros.

## Captura visual experimental

A captura visual é opcional e só começa com monitoramento ativo, estratégia visual escolhida e uma janela Uber autorizada. No Android 14+, o serviço chama exclusivamente `takeScreenshotOfWindow()`; o sistema valida a propriedade da janela antes e depois da captura, e callbacks são descartados se a autorização expirar. A imagem é processada em memória. Nem screenshots nem texto OCR sem sanitização são persistidos. O OCR usa o modelo latino embarcado do ML Kit e funciona offline após a instalação. As permissões `INTERNET` e `ACCESS_NETWORK_STATE` declaradas por bibliotecas de transporte são removidas do manifesto final; a POC não envia imagens ou textos para servidores. No Android 10 a 13, o serviço não declara capacidade de screenshot e a estratégia visual usa somente os dados de acessibilidade disponíveis.

O serviço pede eventos somente do pacote `com.ubercab.driver`. Para detectar saída do Uber e respeitar sobreposições de acessibilidade, consulta `getWindows()` e o pacote/tipo/estado das janelas; não percorre árvores de aplicativos externos. Ao registrar metadados de janelas externas, o diagnóstico grava apenas o rótulo `external`, nunca o nome do pacote ou os limites da janela.

O fluxo separa as fontes em `app/.../capture` e as regras independentes do Android em `core/.../capture`: o detector agrupa linhas por proximidade relativa e evidências visuais; cada região candidata ainda passa pelo `OfferParser` estrito existente. Bônus e preços dinâmicos isolados não viram oferta. Quando as duas fontes estão ativas, só são combinadas se a identidade da oferta for compatível; divergências são registradas e não geram cartão. A máquina de estados e o `OverlayController` existentes continuam responsáveis por ciclo de vida e apresentação.

| Estratégia | Comportamento |
|---|---|
| Somente acessibilidade | Mantém o fluxo atual e não captura screenshots; é o padrão seguro. |
| Somente OCR | Usa eventos de janela Uber para disparar captura de janela (Android 14+) e extrai a oferta pela imagem. |
| Híbrido | Prioriza acessibilidade e tenta OCR quando a captura estrutural não é aceita. |
| Diagnóstico comparativo | Executa acessibilidade e OCR em paralelo lógico, registra tempos, campos e divergências sem criar cartões duplicados. |

As chamadas são assíncronas, serializadas e limitadas a uma captura a cada 700 ms; resultados com mais de 2,5 s ou de outra janela são descartados. Desativar o monitoramento limpa a fila de snapshots, invalida screenshots/OCR em andamento e fecha o reconhecedor. Um callback antigo não pode voltar a ser aceito depois que o usuário reativar o monitoramento. O Android não expõe cancelamento garantido de uma solicitação de screenshot que já foi enviada; se ela retornar depois da desativação, o buffer é descartado sem converter, reconhecer ou persistir seu conteúdo. A instância do reconhecedor é reutilizada durante a sessão autorizada e bitmaps são descartados após o OCR.

| Android | Captura usada | Limitação e proteção |
|---|---|---|
| API 29–33 | Sem screenshot; acessibilidade continua disponível. | A captura visual fica indisponível porque a API da tela inteira não garante isolamento da janela. |
| API 34+ | `takeScreenshotOfWindow()` somente para a janela Uber. | Requer janela Uber visível e contexto em primeiro plano. Pode falhar em janelas `FLAG_SECURE`, indisponíveis ou sob limite de frequência do Android. Sobreposições de acessibilidade externas são toleradas quando a janela Uber segue autorizada; uma janela de aplicativo externo ativa bloqueia a captura. |

O OCR reconhece somente o idioma latino configurado; erros de leitura, ofertas fora do padrão visual e alterações futuras no layout da Uber podem reduzir a detecção. O modo OCR não relaxa as regras de validação do parser. O app é destinado a uso sozinho como auxiliar durante jornadas na Uber. As mudanças desta revisão ainda precisam de validação física; não se declara a estabilização homologada antes desse teste.

Dependência adicionada: `com.google.mlkit:text-recognition:16.0.1`, distribuída sob os [Termos de Serviço do Google ML Kit](https://developers.google.com/ml-kit/terms). O modelo é empacotado no app. O APK universal debug desta revisão tem 59.100.429 bytes (56,36 MiB), contra 13.968.966 bytes (13,32 MiB) no APK debug anterior: aumento de aproximadamente 45,13 MB (43,04 MiB). A inspeção do APK atribui cerca de 39,14 MiB às bibliotecas nativas de OCR de quatro ABIs e 1,22 MiB aos assets comprimidos do modelo; o restante inclui mudanças de código e dependências do projeto. O APK universal mantém as bibliotecas de `arm64-v8a`, `armeabi-v7a`, `x86` e `x86_64`, então esse artefato de debug não reduz o download ao ABI do aparelho.

Referências oficiais: [ML Kit Text Recognition v2 para Android](https://developers.google.com/ml-kit/vision/text-recognition/v2/android), [AccessibilityService.takeScreenshot](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#takeScreenshot(int,java.util.concurrent.Executor,android.accessibilityservice.AccessibilityService.TakeScreenshotCallback)) e [AccessibilityService.takeScreenshotOfWindow](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#takeScreenshotOfWindow(int,java.util.concurrent.Executor,android.accessibilityservice.AccessibilityService.TakeScreenshotCallback)).

## Pré-requisitos

- JDK 21 configurado em `JAVA_HOME`
- Android SDK com a plataforma API 37.0 Preview e Android SDK Build Tools 37
- ADB para instalar o APK em aparelho físico
- Na primeira compilação, acesso aos repositórios Google Maven e Maven Central para baixar o Gradle e as dependências

Combinação usada nesta revisão: Java 21, Gradle Wrapper 9.6.0, Android Gradle Plugin 9.5.0, `compileSdk 37`, `targetSdk 36` e `minSdk 29`. O pacote do Android 17 Preview para API 37.0 tem o identificador `platforms;android-37.0` (não `platforms;android-37`); a CI o instala pelo canal Canary (`sdkmanager --channel=3`). O log da execução confirma que as licenças foram aceitas e que o erro era o identificador inexistente do pacote. O AGP 9.5.0 suporta API 37 ([notas do AGP 9.5.0](https://developer.android.com/build/releases/agp-9-5-0-release-notes)); o SDK Manager documenta `--channel=3` para incluir pacotes Canary ([documentação do sdkmanager](https://developer.android.com/tools/sdkmanager)); Gradle suporta execução em Java 21 ([compatibilidade do Gradle](https://docs.gradle.org/current/userguide/compatibility.html)).

Para instalar os pacotes manualmente no Windows, use o SDK Manager do Android Studio ou execute no terminal em que `sdkmanager` está no `PATH`:

```powershell
sdkmanager --channel=3 "platforms;android-37.0" "build-tools;37.0.0"
```

Confira as ferramentas:

```powershell
java -version
adb version
```

## Compilar e testar

Na raiz do projeto, no PowerShell:

```powershell
.\gradlew.bat clean
.\gradlew.bat :core:test
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:lintDebug
.\gradlew.bat :app:assembleDebug
```

O APK de debug é gerado em:

```text
app/build/outputs/apk/debug/app-debug.apk
```

## Instalação e habilitação no celular

1. Ative a depuração USB no Android, aceite a autorização RSA no aparelho e confira a conexão:

   ```powershell
   $adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'
   & $adb devices -l
   ```

   O dispositivo deve aparecer com o estado `device`.
2. Instale o APK:

   ```powershell
   $adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'
   & $adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

3. Abra **Driver Assistant** e toque em **Abrir configurações de acessibilidade**.
4. Habilite **Monitoramento do Uber Driver**. O Android pode pedir confirmação adicional para um APK instalado fora da Play Store; isso depende da versão e do fabricante.
5. Volte ao app e ative o monitoramento. Abra o Uber Driver.
6. O cartão usa `TYPE_ACCESSIBILITY_OVERLAY`, com `FLAG_NOT_TOUCHABLE` e `FLAG_NOT_FOCUSABLE`; ele não executa ações de aceite ou recusa.
7. Use **Testar semáforo (simulado)** para conferir as regras na tela do Driver Assistant.
8. Para conferir o cartão Android real, habilite o serviço e o monitoramento, abra **Testar cartão flutuante** e escolha um cenário. A simulação não incrementa contadores reais; o cartão mostra “SIMULAÇÃO”. Não há cenário disponível enquanto uma oferta real estiver ativa.
9. Teste a mudança de app, a expiração configurada e o desligamento do monitoramento. Compare os valores do cartão com a tela do Uber Driver sem interagir com os botões de aceite ou recusa.

O serviço recebe metadados de eventos de acessibilidade para acompanhar mudanças de janela. Ele só percorre e analisa a árvore quando a raiz pertence ao package `com.ubercab.driver`; para outros apps, não lê texto, descrições ou componentes filhos. Janelas externas são registradas apenas por pacote, tipo e metadados limitados, sem misturar seu conteúdo à oferta Uber.

## Diagnóstico

Antes de uma validação física, use **Preparar para testar** na tela principal. O botão verifica a conexão real do serviço e, quando conectado, ativa monitoramento, cartão e diagnóstico detalhado; inicia uma sessão local se ainda não houver uma. Ele preserva os registros existentes, os limites do semáforo, a estratégia de captura e a duração configurada do cartão. Só considere o app pronto quando o status mostrar **PRONTO**.

O Android/HyperOS pode listar um serviço de acessibilidade como habilitado sem mantê-lo conectado. Nesse caso, o botão abre as configurações e orienta a desligar e ligar manualmente **Monitoramento do Uber Driver**. Ao retornar, o app aguarda a reconexão e conclui a preparação automaticamente. O Android exige essa ação manual; o app não pode reiniciar nem ativar serviços de acessibilidade por conta própria. A mesma recuperação pode ser necessária para outros apps com serviços de acessibilidade.

Os eventos resumidos aparecem na tela principal e são escritos no Logcat com estas tags:

```powershell
adb logcat -s DA_ACCESSIBILITY DA_PARSER DA_OFFER DA_CALCULATOR DA_OVERLAY DA_CONFIG
```

**Exportar logs de diagnóstico** continua oferecendo o resumo curto pelo seletor de compartilhamento. Para a investigação da regressão, use a nova captura detalhada temporária na tela inicial:

1. Confirme na tela inicial que o serviço de acessibilidade está conectado. **Diagnóstico**, **Monitoramento** e **Cartão configurado** aparecem como estados separados. Toque em **Iniciar diagnóstico**. Se o monitoramento estiver desligado, a sessão registra somente metadados técnicos: não lê conteúdo, não executa parser/OCR, não consulta janelas periodicamente e não mostra cartão.
2. Deixe o Driver Assistant em segundo plano e use o Uber Driver normalmente. A captura permanece no aparelho, sem USB, ADB, Android Studio, Codex ou internet.
3. Depois do teste, volte ao Driver Assistant e toque em **Encerrar diagnóstico**.
4. Toque em **Exportar sessão ZIP (JSON)**. O arquivo fica em `Downloads/Driver Assistant/driver-assistant-diagnostic-AAAAmmdd-HHmmss.zip`. `diagnostics.json` contém eventos cronológicos e snapshots anonimizados; `summary.json` traz um resumo separado para cada sessão de captura, com oferta completa/incompleta, fontes, divergências, rejeições, tempo até exibição e nota, duração/remoção do cartão, conexões/interrupções do serviço, tentativas e resultados de recuperação, tempo de indisponibilidade observado, tempos médios/máximos/p95, falhas, memória e descartes da fila. Cada registro tem `session_id` para distinguir sessões preservadas.
5. **Limite de armazenamento** oferece 10, 25, 50 ou 100 MB; começa em 50 MB. Cada sessão encerra automaticamente após 8 horas ou quando atinge o limite. Registros são gravados progressivamente em armazenamento privado; a fila em memória tem limite de 8 MB e contabiliza descartes no resumo. Sessões encerradas ficam disponíveis por até 7 dias ou até **Limpar dados de diagnóstico**.

A captura detalhada fica desativada até o usuário iniciá-la. Snapshots guardam ordem, hierarquia, classe, ID, visibilidade e textos relevantes anonimizados do Uber Driver. Valores de nota, preço e medida fragmentados são mantidos somente quando os elementos próximos fornecem contexto. O conteúdo das árvores de outros apps nunca é lido ou salvo; eventos externos são resumidos por pacote/tipo e metadados da janela. A fila é limitada a oito snapshots, coalesce o trabalho repetido da mesma janela e protege snapshots com sinais de oferta de eventos comuns do mapa. Uma subárvore capturada no callback não fica esperando para consultar a árvore viva depois. Parsing, máquina de estados e escrita do diagnóstico rodam na thread de análise.

Com o monitoramento ativo, uma rotina consulta as janelas pertencentes ao pacote Uber mesmo antes de reconhecer a primeira oferta. Ela começa em 350 ms, recua para 1 s após uma leitura estável e para 1,5 s quando nenhuma janela Uber está acessível. Um evento novo ou sinal de oferta restaura a frequência rápida. O ciclo não acumula consultas simultâneas. Eventos capturam no callback um contexto limitado a 64 nós; o polling limita a leitura completa a 220 nós por janela e examina até três janelas Uber, começando pelas ativas/focadas. A maior árvore do diagnóstico anterior tinha 194 nós. Uma árvore truncada pode ser analisada para uma oferta presente, mas não serve sozinha para declarar seu desaparecimento. Rejeições de subárvores parciais de eventos também não encerram uma oferta.

Os campos já observados são mantidos quando uma captura posterior vem parcial. Novos dados completam a oferta; valores divergentes da acessibilidade atualizam imediatamente e divergências lidas somente por OCR precisam se repetir dentro de 3 segundos antes de substituir um valor confirmado. Quando o serviço recebe uma interrupção temporária, ele limpa o cartão e agenda recuperação; um novo evento também retoma o processamento. Se o Android desconectar e destruir o serviço, a reconexão continua dependendo do próprio sistema e do serviço de acessibilidade habilitado.

### Supervisão e recuperação do serviço

A tela principal mostra a saúde interna separada do estado de monitoramento. Os estados são `DISABLED`, `DISCONNECTED`, `INITIALIZING`, `OPERATIONAL`, `DEGRADED`, `STALLED`, `RECOVERING` e `MANUAL_RECOVERY_REQUIRED`. A avaliação usa `SystemClock.elapsedRealtime()` e não interpreta Uber fora de primeiro plano, Uber offline, ausência de ofertas, eventos da Uber ou screenshots inexistentes como falha.

Com o monitoramento ativo, a thread de análise envia heartbeat a cada 5 segundos e a tela principal supervisiona a cada 10 segundos. A supervisão acompanha thread/heartbeat, polling, idade da fila, screenshot e OCR pendentes; ela não solicita screenshots ou OCR adicionais para testar a saúde. Os limites são 15 segundos para inicialização, 20 segundos para heartbeat, polling em andamento e operações visuais, 15 segundos para polling sem conclusão recente e idade máxima da fila. Registros detalhados incluem os últimos horários monotônicos de conexão, interrupção, evento de acessibilidade, evento Uber, parser, polling, screenshot e OCR.

Quando o serviço está vinculado e uma rotina fica comprovadamente parada, o watchdog tenta recuperar o componente afetado. As tentativas são single-flight, limitadas a três, com espera progressiva. A tentativa só é contada como bem-sucedida depois de um heartbeat novo e um ciclo de polling concluído. Capturas expiradas são invalidadas por token: callbacks antigos não podem reabrir a captura nem gerar um cartão atrasado. Uma thread de análise viva mas sem resposta não é duplicada; após o limite, a tela exige intervenção manual. A recuperação reinicializa apenas rotinas locais e preserva preferências, duração do cartão (incluindo os 8 segundos configurados), limites do semáforo e arquivos da sessão.

Se o serviço estiver habilitado no Android, mas não vinculado, ou se uma thread viva não puder ser reiniciada com segurança, o Driver Assistant não pode desligar/ligar acessibilidade sozinho. **Preparar para testar** mostra o estado e mantém a preparação pendente ao voltar das configurações, inclusive após recriação da `MainActivity`; ela só informa **PRONTO** quando serviço, monitoramento, cartão, diagnóstico detalhado e rotinas internas estiverem operacionais. Ao esgotar tentativas, desligue e ligue manualmente **Monitoramento do Uber Driver** em Acessibilidade. Se o processo for encerrado pelo Android ou pelo fabricante, o próprio processo não pode detectá-lo enquanto estiver encerrado; reconexão só é observada quando o Android voltar a iniciar/vincular o serviço.

A tela consulta `PowerManager.isIgnoringBatteryOptimizations()` para mostrar o estado real da lista de energia padrão do Android. Isso não revela os controles proprietários do HyperOS; a tela orienta a conferir **Economia de bateria: Sem restrições** e **Inicialização automática** no Xiaomi, sem afirmar que essas opções estão ligadas. Não foi adicionado Foreground Service: o watchdog roda dentro do `AccessibilityService` já habilitado, e outro serviço exigiria notificação persistente, tipos e permissões compatíveis com Android atual sem conseguir religar um serviço de acessibilidade desconectado. A API oficial ressalta que Foreground Services são visíveis ao usuário e sujeitos a restrições de início em segundo plano ([documentação Android](https://developer.android.com/develop/background-work/services/fgs)); a consulta da exceção de bateria é feita pela API pública [`PowerManager.isIgnoringBatteryOptimizations`](https://developer.android.com/reference/android/os/PowerManager#isIgnoringBatteryOptimizations(java.lang.String)).

O impacto esperado é baixo: dois heartbeats/checks leves enquanto o monitoramento já está ativo; não são mantidas wakelocks e não há captura visual contínua. O Android/HyperOS ainda pode suspender ou matar o processo por política do fabricante, e a validade dessas orientações precisa ser confirmada no Xiaomi físico usado no teste.

O ZIP mantém os eventos originais; `summary.json` é derivado desses eventos durante a exportação e não substitui os dados detalhados. Durações do cartão são calculadas com relógio monotônico no momento da remoção, expiração ou substituição por uma nova oferta. Atualizações de conteúdo do mesmo cartão não reiniciam o temporizador; confirmações novas do mesmo anúncio podem mantê-lo visível até a oferta desaparecer.

### Evidência da sessão de 27/11 e causa confirmada

O arquivo `driver-assistant-diagnostic-20261127-session.json` contém 306 registros, 178 eventos de acessibilidade, 27 snapshots e 26 resultados do parser. Todas as 26 execuções indicaram `monitoring_enabled=true`; nenhuma foi aceita. As rejeições foram 15 por contexto de mapa, 10 por falta de ação/valor rotulado e 1 por mapa de oportunidades offline. Houve dois registros de estouro da fila; o atraso registrado chegou a 2.768 ms, a leitura da árvore a 1.083 ms e o processamento total a 3.629 ms. O usuário confirmou que duas ofertas reais foram exibidas durante a sessão; portanto, esses dados mostram que o app não as reconheceu, não que elas não existiram.

Na implementação anterior, a fila guardava apenas metadados do evento. A thread de análise consultava a janela viva depois, podendo ler uma tela posterior; enquanto isso, eventos de conteúdo acumulavam e eram descartados. O polling também só começava depois de uma oferta já reconhecida. Esses dois gargalos estão confirmados no código e nos tempos do diagnóstico. Os IDs `ub_driver_offers_browse_*` e `ub__driver_job_offers_pill_*` apareceram visíveis em alguns snapshots e invisíveis em outros. Eles identificam a área de ofertas/oportunidades, mas não provam por si só que um cartão de corrida esteja presente; são usados apenas para preservar/priorizar a captura.

As regras do `OfferParser` e os limites do semáforo não foram alterados. A validação no aparelho ainda precisa confirmar se o evento da oferta real expõe dados suficientes na subárvore capturada e se o polling de 220 nós termina rápido o bastante no Xiaomi. A coleta nova registra `snapshot_origin`, idade do evento na recepção, tempos monotônicos de captura/fila/leitura/parsing/escrita e o resultado de cada janela; isso permitirá localizar a etapa da próxima oferta sem gravar conteúdo de outros apps.

### Correção da regressão de contexto da página (30/11/2026)

A captura anonimizada de 30/11 teve 3.193 eventos, 15 candidatos aceitos apenas pelo OCR e quatro bloqueios explícitos por `uber_home_tab_not_confirmed`; nenhum deles chegou à solicitação do cartão. A causa estava em dois pontos do serviço: um snapshot `UNKNOWN` podia desativar/resetar a máquina de estados e, depois, `applyOffer()` exigia que a observação mais recente fosse exatamente `HOME`. A ausência temporária das abas, portanto, era tratada como saída da página inicial.

Agora o serviço mantém separados o contexto observado, a última aba confirmada e o contexto efetivo. `HOME` permite o fluxo normal. `OTHER` invalida a autorização herdada e remove o cartão. `UNKNOWN` preserva uma confirmação recente de `HOME` enquanto janelas do pacote `com.ubercab.driver` continuam sendo observadas; IDs internos de janela podem mudar sem quebrar essa continuidade. Uma ausência prolongada das janelas (10 segundos) invalida a continuidade. Depois de `OTHER`, `UNKNOWN` continua bloqueado até uma nova confirmação de `HOME`. Sem contexto anterior, só é permitido um resultado já aceito pelo parser que contenha sinal explícito/estruturado de oferta, valor, categoria e pelo menos dois campos de rota. A nota do passageiro não é necessária. Um valor de mapa, bônus, missão ou saldo sem aceitação do parser continua bloqueado.

Cada processamento correlaciona parser, contexto, transição da máquina e overlay por `correlation_id`. `OCR_PROCESSING_COMPLETE.overlay_requested` agora indica a solicitação real ao controlador, não apenas a existência de um candidato. A regra do parser e os parâmetros de rentabilidade permaneceram inalterados. Os casos automatizados usam textos sintéticos e anonimizados; não comprovam que a captura real foi corrigida sem uma nova validação física.

O modo **Diagnóstico detalhado da estrutura acessível** nas configurações continua separado e desligado por padrão. Ele grava o resumo estrutural já existente; a sessão temporária acima registra os dados necessários para a investigação e exporta JSON.

A tela separa o serviço conectado, a permissão habilitada, o monitoramento, se a Uber já foi vista, se está em primeiro plano agora (quando a janela ativa permite determinar), se há oferta ativa e se o cartão está visível. “Último evento” é histórico e não é apresentado como estado atual.

Os limites iniciais continuam sendo R$/km vermelho abaixo de `1,40` e verde a partir de `1,80`; R$/hora vermelho abaixo de `30,00` e verde a partir de `40,00`; nota vermelha abaixo de `4,30` e verde a partir de `4,90`. Indicadores, estratégia, duração, posição e campos visíveis continuam configuráveis e persistidos localmente.

### Indicador de distância até o passageiro

A distância até o embarque é um quarto indicador independente, com sinal invertido em relação aos indicadores financeiros: por padrão, fica verde até `3,0 km`, amarelo acima de `3,0 km` até `5,0 km` inclusive e vermelho acima de `5,0 km`. Os dois limites e a habilitação do indicador são configuráveis em **Configurações do semáforo e cartão**; valores inválidos, negativos ou indisponíveis não recebem classificação. O indicador é ligado por padrão e não conta como indicador financeiro: sozinho, não produz uma recomendação geral conclusiva. Na estratégia **Financeiro verde**, distância verde/amarela não conta como ganho financeiro verde, mas uma distância vermelha ainda pode tornar o resultado geral vermelho; na estratégia **Pior indicador habilitado**, participa normalmente da pior sinalização.

A opção **Distância até passageiro (indicador)** controla sua apresentação na grade do cartão, independentemente de **Avaliar distância até o passageiro**, que controla sua participação na classificação. A informação complementar de embarque continua configurável separadamente e mostra o tempo sem repetir a distância quando o indicador já estiver visível. Com quatro indicadores visíveis, o cartão os distribui em duas linhas; com menos indicadores, organiza os itens sem deixar espaços vazios. A distância mantém precisão visual suficiente para não arredondar um valor para outra faixa de cor. Preferências antigas sem esses novos campos carregam os limites padrão na leitura, sem apagar ou redefinir outras preferências salvas.

## GitHub Actions

O workflow `.github/workflows/android-ci.yml` é executado em pushes e pull requests para `main` e `develop`. Ele valida o Gradle Wrapper, configura Java 21 e Android API 37, executa compilação do `core`, testes, Android Lint e APK debug e publica o APK e relatórios como artefatos da execução. Não há publicação na Play Store.

## Limitações conhecidas

- A árvore de acessibilidade do Uber Driver pode omitir campos ou mudar entre versões, aparelhos, regiões e tipos de oferta. Campos ausentes continuam indisponíveis; a POC não inventa valores.
- Nenhum layout real da Uber é presumido. Os exemplos unitários são fixtures simuladas; a detecção e o cartão ainda precisam ser validados em aparelho físico com a versão do Uber Driver usada pelo motorista. Não se afirma que a integração real esteja funcionando antes dessa validação.
- A sessão temporária preserva uma árvore anonimizada do Uber Driver. A anonimização depende dos padrões reconhecíveis de nome/endereço/telefone; revise o ZIP antes de compartilhar. O arquivo permanece local até o usuário exportá-lo.
- As mudanças desta revisão ainda não foram validadas em uma jornada física. O próximo teste deve usar o Driver Assistant como único app auxiliar, iniciar o diagnóstico antes de ficar online, testar algumas ofertas e exportar a sessão; os eventos `PARSER_RESULT`, `LIFECYCLE_RESULT`, `OFFER_FIELD_*` e `OVERLAY_*` mostrarão os tempos e as transições observadas.
- A POC não usa backend, rede, autenticação, Room/SQLite, GPS, localização, notificações, acessibilidade para aceitar/recusar, root ou APIs privadas da Uber.
- Não há detecção de corrida aceita, histórico, jornadas, veículos, combustível, manutenção, backup ou integração com a 99.

### Acessibilidade e Google Play

O serviço requer ativação explícita pelo usuário e deve ser explicado com transparência antes da ativação. A política da Google Play exige declaração e divulgação adequadas para o uso da Accessibility API e restringe usos que iniciem, planejem ou executem ações de forma autônoma. Esta POC limita-se a leitura para análise e exibição; não toma decisões pelo motorista. A aprovação para publicação depende de revisão e das políticas vigentes.

Referências oficiais: [Accessibility services](https://developer.android.com/guide/topics/ui/accessibility/service), [AccessibilityService.TYPE_ACCESSIBILITY_OVERLAY](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#TYPE_ACCESSIBILITY_OVERLAY) e [Google Play Accessibility API policy](https://support.google.com/googleplay/android-developer/answer/10964491).

## Roadmap (fora desta fase)

- Identificação automática de corridas aceitas, embarque, finalização e cancelamento
- Histórico de corridas e persistência com Room/SQLite
- Controle de jornadas de trabalho
- Monitoramento GPS em segundo plano
- Quilometragem total da jornada, até o embarque, com passageiro e sem corrida ativa
- Cadastro de veículos
- Controle de abastecimentos, consumo médio e custo de combustível por km
- Manutenção por quilometragem e provisionamento de custos
- Dashboard financeiro
- Backup e restauração
- Integração com a 99

O roadmap não inclui cálculo de depreciação do veículo.
