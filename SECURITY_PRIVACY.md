# Segurança e privacidade — Driver Assistant POC

Auditoria da branch `develop`, revisão de 7 de dezembro de 2026. O aplicativo continua sendo uma POC; esta revisão reduz acesso e documenta os limites atuais, sem afirmar que a mensagem de segurança do Nubank foi resolvida.

## Permissões e capacidades

| Permissão/capacidade | Onde aparece | Uso e necessidade |
|---|---|---|
| `INTERNET` | Ausente do manifesto mesclado | Nenhum componente do app implementa acesso de rede. A permissão é removida durante o merge, inclusive se bibliotecas a sugerirem. |
| `ACCESS_NETWORK_STATE` | Ausente do manifesto mesclado | Não é consultada e é removida durante o merge. |
| `com.driverassistant.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | Manifesto mesclado, permissão de assinatura | Permissão interna gerada pelo AndroidX para proteger receptores dinâmicos não exportados; não é uma permissão de usuário nem dá acesso a recursos do sistema. |
| `BIND_ACCESSIBILITY_SERVICE` | Protege o serviço declarado | Necessária para o Android, e não outros aplicativos, vincular o `UberAccessibilityService`. O serviço só recebe eventos solicitados do pacote `com.ubercab.driver`. |
| `canRetrieveWindowContent` | Configuração do serviço | Necessária para ler a árvore do Uber Driver e determinar a propriedade/tipo/estado das janelas. Enquanto o monitoramento está ligado, o conteúdo lido para oferta vem apenas de janelas Uber. Para outros aplicativos, o serviço consulta apenas metadados de janela e não percorre a árvore. |
| `canTakeScreenshot` | Somente `res/xml-v34/accessibility_service_config.xml` | Necessária para o OCR opcional e selecionado pelo usuário. Só usa `takeScreenshotOfWindow()` para a janela Uber, com monitoramento ligado; valida a janela antes e depois. Em API 29–33, essa capacidade não é declarada e o OCR visual fica indisponível. |
| `canPerformGestures` | Não declarado | O serviço não pede capacidade de gestos e o código não chama `dispatchGesture`, `performAction` nem automatiza aceite/recusa. |
| `SYSTEM_ALERT_WINDOW` | Ausente | O cartão usa `TYPE_ACCESSIBILITY_OVERLAY`, disponível ao serviço já autorizado; não pede permissão geral de sobreposição. As flags incluem `FLAG_NOT_FOCUSABLE` e `FLAG_NOT_TOUCHABLE`. A exibição revalida monitoramento, token, serviço, janela Uber, contexto efetivamente autorizado pelo rastreador e identidade/sessão da oferta. |
| Localização, telefone, armazenamento compartilhado, notificações e outras permissões perigosas | Ausentes | Não são necessárias para esta POC. |

O XML restringe os eventos de acessibilidade ao pacote do Uber Driver e solicita apenas eventos de estado/conteúdo de janela e texto. As flags retidas são `flagReportViewIds` (identificar elementos Uber) e `flagRetrieveInteractiveWindows` (determinar janela/aba e saída do Uber). `flagIncludeNotImportantViews` permanece removida. Os testes unitários existentes usam árvores simuladas e não comparam a mesma oferta física antes/depois da remoção; os diagnósticos locais disponíveis são anteriores à auditoria que removeu a flag. Portanto, não há evidência suficiente para atribuir a perda de campos à flag ou justificar sua restauração. Validar no aparelho a presença de valor, categoria, tempos, distâncias, nota e sinais de navegação; se faltarem, coletar uma sessão anonimizada antes de alterar essa capacidade.

O serviço precisa consultar `getWindows()` para descobrir se uma janela Uber está visível e em primeiro plano. Para janelas externas, ele consulta somente pacote, tipo, camada, estado ativo/focado e, em memória, bounds necessários à validação; não percorre seus nós. Os diagnósticos substituem o nome do pacote externo por `external` e não persistem bounds externos.

## Monitoramento desligado

Desligar o monitoramento não desliga o serviço nas Configurações de acessibilidade do Android e não revoga as capacidades concedidas pelo sistema. Para revogar a autorização, o usuário precisa desligar o serviço nas Configurações Android.

Com o monitoramento desligado, o Driver Assistant não inicia árvore, parser, screenshot, OCR, polling, máquina de estados ou cartão. Se uma sessão de diagnóstico estiver explicitamente ativa, registra somente metadados técnicos de evento, como tipo, pacote Uber e ID da janela. Ao desligar, limpa snapshots pendentes, invalida tokens de screenshots/OCR, descarta callbacks antigos mesmo após uma reativação voluntária, fecha o reconhecedor e remove o cartão. O watchdog e a recuperação não são executados nesse estado e não reativam o monitoramento.

Uma solicitação de screenshot já enviada ao Android não oferece cancelamento garantido. Se o callback chegar após a desativação, a operação é invalidada e seu buffer é descartado sem conversão para bitmap, OCR, persistência ou aplicação do resultado. Um processamento OCR já entregue à biblioteca pode terminar internamente; o Driver Assistant não consome nem aplica o resultado após a revogação do token.

## Isolamento de janela e sobreposição

- Em Android 14/API 34 ou superior, o OCR solicita apenas a janela Uber por `takeScreenshotOfWindow()`. A política verifica a janela e o contexto antes da chamada e novamente antes de aceitar o bitmap e o resultado OCR.
- Em Android 10–13/API 29–33, o fallback que capturava o display inteiro e recortava depois foi removido. A árvore de acessibilidade continua disponível; screenshots/OCR não.
- Um aplicativo externo ativo bloqueia captura e exibição. Uma janela de sobreposição de acessibilidade pode coexistir se a Uber também tiver evidência própria de primeiro plano: raiz ativa da Uber, janela Uber ativa ou janela Uber focada. A sobreposição externa, sozinha, nunca autoriza a captura ou o cartão. O texto de aplicativos externos nunca é enviado ao parser/OCR.
- A autorização da aba usa a decisão efetiva de `UberPageContextTracker`, não apenas o contexto observado no snapshot atual. Assim, `HOME → UNKNOWN` transitório pode manter uma oferta já autorizada enquanto a evidência e a janela Uber continuam válidas; `UNKNOWN` inicial continua exigindo evidência forte e `OTHER` confirmado revoga a autorização. O cartão revalida contexto, foreground, token, sessão e identidade da oferta na thread principal.
- O polling de janelas continua sem depender de novos eventos da Uber: 350 ms após atividade, 1 s em tela estável e 1,5 s quando nenhuma janela Uber está visível. Ele consulta metadados de propriedade/atividade das janelas externas, sem ler suas árvores, e oculta o cartão quando a Uber deixa de estar autorizada.
- Telas `FLAG_SECURE`, janelas ausentes e limites impostos pelo Android são respeitados; não há fallback para contornar essas restrições.

O estado de janela depende das informações públicas que o Android e o fabricante expõem. A regra de coexistência com Rota Pro precisa ser validada no Xiaomi físico; as políticas de acessibilidade do HyperOS podem apresentar combinações de janelas diferentes das fixtures unitárias.

## Dados e armazenamento

- Diagnóstico detalhado inicia somente após ação explícita na interface e grava em `filesDir/diagnostics`, diretório interno privado do app, com limite configurável (50 MB por padrão) e retenção limitada.
- Logs persistidos mantêm campos técnicos e fragmentos relevantes anonimizados. As imagens não são gravadas; os textos OCR são sanitizados antes da exportação. Snapshots da árvore do Uber podem conter fare, categoria, nota, unidades, IDs e estrutura de nós, com endereços e identificadores pessoais redigidos por regras locais.
- A sanitização é heurística; antes de compartilhar um ZIP, o usuário deve revisar o conteúdo. Um texto não previsto pelo sanitizador ainda pode escapar da redação.
- A exportação ZIP só ocorre após ação do usuário e escolha de destino. Não há envio automático.
- `android:allowBackup="false"` desativa backup/restore padrão; o comportamento de migração entre aparelhos pode ter variações do fabricante. `android:usesCleartextTraffic="false"` desativa tráfego HTTP sem TLS.
- A dependência `com.google.mlkit:text-recognition` inclui o modelo latino no APK. A documentação oficial do ML Kit classifica esse artefato como bundled; a POC não usa o artefato de modelo baixado pelo Play Services. O manifesto mesclado não concede `INTERNET`; a árvore de código da aplicação não contém clientes HTTP/socket ou APIs de rede.

## Componentes e dependências mesclados

Componentes próprios:

- `MainActivity`: exportada apenas como launcher do app.
- `SettingsActivity`: não exportada.
- `UberAccessibilityService`: exportado para o sistema poder vinculá-lo, protegido por `android.permission.BIND_ACCESSIBILITY_SERVICE`.

As bibliotecas adicionam inicializadores/provedores e serviços do AndroidX/ML Kit, todos não exportados. O receptor opcional do ProfileInstaller, que era exportado com `android.permission.DUMP`, foi removido porque a POC não empacota baseline profile; os inicializadores privados do AndroidX permanecem. A permissão customizada de receiver AndroidX é de assinatura. `scripts/verify_security_manifest.py` agora usa allowlists exatas para permissões, permissões customizadas e componentes exportados, exige `android:exported` explícito e verifica os manifestos mesclados debug e release em CI. As capacidades e flags de acessibilidade também são comparadas com os valores revisados.

Dependências de execução declaradas: AndroidX AppCompat, Material Components, módulo `core` e ML Kit Text Recognition bundled. A árvore resolvida inclui inicialização AndroidX, Google Play Services common/Tasks e DataTransport como dependências de biblioteca. Não foram encontrados SDKs de anúncio, analytics de produto ou crash reporting no Gradle do app. Sem `INTERNET`, essas dependências não têm permissão de rede concedida pelo manifesto mesclado. CI e build usam repositórios para baixar dependências durante desenvolvimento; isso não adiciona acesso de rede em execução ao APK.

## Build e assinatura

- O build `debug` é `debuggable=true` e usa a debug keystore local do Android Gradle Plugin, fora do repositório.
- Não há chaves ou configuração de assinatura de `release` no repositório. O build `release` padrão do AGP não é debuggable, mas não tem assinatura de distribuição configurada e não habilita minificação explicitamente. Não distribuir esse APK como lançamento.
- Uma build de release distribuível deve ser assinada legitimamente com chave protegida fora do repositório (por exemplo, secret do pipeline); nenhuma chave foi criada ou versionada nesta tarefa.
- Package/application ID (`com.driverassistant`), nome, identidade e assinatura existente não foram alterados para influenciar decisões de outro app.

## Relação com o aviso do Nubank

Fato observado pelo usuário: o Nubank bloqueou o acesso enquanto o Driver Assistant estava instalado, inclusive com o monitoramento desativado; após desinstalar o Driver Assistant, o Nubank voltou a funcionar. Isso não identifica qual característica motivou o aviso. Esta auditoria não procura critérios internos do Nubank e não tenta ocultar o serviço, mudar identidade/assinatura ou contornar controles do banco. As mudanças reduzem capacidades e leituras desnecessárias, mas não provam nem garantem compatibilidade com o Nubank. Se o aviso continuar, a recomendação é procurar o suporte oficial do Nubank e manter o serviço desativado enquanto necessário.

## Validação pendente

Testes unitários demonstram políticas puras de revogação de tokens, autorização de janelas, acesso externo e limitação de API. Eles não demonstram a classificação real de janelas no Xiaomi, a coexistência física com Rota Pro, nem o comportamento do Nubank. Esses pontos ainda exigem validação no aparelho; nenhuma oferta Uber real ou compatibilidade bancária é declarada homologada.
