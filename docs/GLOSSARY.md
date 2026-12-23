# Glossary

One word for each idea, in every language the app ships in. Use these words in `strings.xml`, in the screens and in docs. Add a new word here before you use it.

This file backs the Settings and routing design ([settings-and-routing](designs/settings-and-routing.md)). CI does not read it. `scripts/check_locales.py` and `LocalizationResourceTest` check the resources, and `LanguageNeutralWordingTest` checks the wording rules below.

---

## Rules for every locale

* The app is language neutral. Never write wording about converting text between languages or about learning languages, and never name one language as the app's purpose. The tests reject the words in the `forbidden=` line of `scripts/check-listing.sh` and the matching word stems in Spanish, French, Russian, Chinese, Japanese and Turkish.
* Use plain words. Prefer the word people already see in their phone's own apps.
* No dashes as separators. Use a comma, a colon or a new sentence.
* Keep placeholders (`%1$s`, `%2$d`) and their order rules intact. `check_locales.py` fails on a mismatch.
* Escape apostrophes (`\'`) in Android resources.
* The product name is BabbleScribe in every locale. Do not change it.
* Frozen names (`kural-voice-v1`, `KURALBK1`, `BFLOW1` and the others in `AGENTS.md`) never appear in user facing text. <!-- brand-legacy -->

---

## Rules for English copy

These rules are for the English source in `values/strings.xml`. The other locales follow the words in the tables below.

* **One term per idea.** Look the idea up here before you write a word. Add a new word to this file before you use it.
* **British spelling.** Write licence, centre, recognise, colour, organise. The strings already do.
* **Say what happened, then one action.** An error says what went wrong in plain words, then names the one thing to do next ("Check the key, then try again"). Do not list three options.
* **Keep technical detail out of user text.** No raw HTTP codes, token or key names, provider response bodies or stack messages. Diagnostics carry those, and carry no key or address.
* **Keep an explanation short.** Aim for 25 words or fewer. Move more to a Learn more screen.
* **Name keys by screen.** A new or rewritten key starts with the screen it appears on (`backup_`, `insights_`, `studio_` for the Recorder), never with the name of a pull request. Do not rename old keys in bulk: the locale files and their checks depend on them.
* **The default voice command phrase is a spoken keyword.** Each locale keeps the phrase it ships today in `default_trigger_phrase`. The app reads that string only when the user never saved a phrase (`command_trigger_phrase`), so changing it would silently move the phrase for people who never saved one. Treat it as a stored value, not as copy to polish.

---

## Today's inconsistency

"Polishing", "Tidy your words", "Light polish" and "Clean up" all name one thing. Use **Polishing** for the step and **Light polish** and **Polished** for the styles. Never use "Clean up": in several locales it reads as erase.

---

## Terms

The English column is the source. The other columns are proposed words, not yet reviewed by a native speaker. The owner's locale review confirms or changes them.

| Idea | English | es | fr | it | ja | pt-BR | ru | tr | zh-CN |
|---|---|---|---|---|---|---|---|---|---|
| note | Note | Nota | Note | Nota | ノート | Nota | Заметка | Not | 笔记 |
| recording | Recording | Grabación | Enregistrement | Registrazione | 録音 | Gravação | Запись | Kayıt | 录音 |
| pin | Pin | Fijar | Épingler | Fissa | ピン留め | Fixar | Закрепить | Sabitle | 置顶 |
| speech | Speech | Voz | Voix | Voce | 音声 | Voz | Речь | Konuşma | 语音 |
| polishing | Polishing | Pulido | Retouche | Rifinitura | 整形 | Refinamento | Улучшение текста | İyileştirme | 润色 |
| writing | Writing | Redacción | Rédaction | Scrittura | 文章作成 | Escrita | Написание | Yazma | 写作 |
| typing | Typing | Entrada | Saisie | Digitazione | 入力 | Digitação | Ввод | Yazı girişi | 输入 |
| delete | Delete | Eliminar | Supprimer | Elimina | 削除 | Excluir | Удалить | Sil | 删除 |
| status board | Status board | Panel de estado | Tableau d'état | Quadro di stato | 状態一覧 | Painel de status | Сводка состояния | Durum panosu | 状态面板 |
| My GPU server | My GPU server | Mi servidor GPU | Mon serveur GPU | Il mio server GPU | 自分のGPUサーバー | Meu servidor GPU | Мой сервер GPU | GPU sunucum | 我的 GPU 服务器 |
| detect automatically | Detect automatically | Detectar automáticamente | Détection automatique | Rileva automaticamente | 自動で検出 | Detectar automaticamente | Определять автоматически | Otomatik algıla | 自动检测 |
| private session | Private session | Sesión privada | Session privée | Sessione privata | プライベートセッション | Sessão privada | Приватный сеанс | Özel oturum | 私密会话 |
| shared audio | Shared audio | Audio compartido | Audio partagé | Audio condiviso | 共有された音声 | Áudio compartilhado | Полученное аудио | Paylaşılan ses | 共享音频 |
| voice note | Voice note | Nota de voz | Note vocale | Nota vocale | 音声メモ | Nota de voz | Голосовая заметка | Sesli not | 语音笔记 |
| writing connection | Writing connection | Conexión de redacción | Connexion de rédaction | Connessione di scrittura | 文章作成の接続 | Conexão de escrita | Подключение для написания | Yazma bağlantısı | 写作连接 |
| advanced | Advanced | Avanzado | Avancé | Avanzate | 詳細設定 | Avançado | Дополнительно | Gelişmiş | 高级 |
| service | Service | Servicio | Service | Servizio | サービス | Serviço | Сервис | Hizmet | 服务 |
| backup (of speech) | Backup | Respaldo | Secours | Riserva | 予備 | Reserva | Запасной вариант | Yedek seçenek | 备用 |
| recap (weekly, and month and year) | Recap | Resumen | Récap | Riepilogo | ふりかえり | Resumo | Итоги | Özet | 回顾 |

Polishing and Edit are never the same word in a locale. Turkish: the polishing word is "iyileştirme" or "iyileştir"; "düzenle" is only for Edit, "düzelt" is only for correcting a single word, and never "cila". Decided on 2026-12-16 (the owner delegated the decision). French: retouche or retoucher. Russian: улучшение or улучшить. Brazilian Portuguese: refinamento or refinar. Spanish: the writing connection is "conexión de redacción", never "de escritura". "Private session" is Приватный сеанс, Özel oturum and 私密会话 everywhere, and "Their terms apply" is condizioni in Italian and 利用条件 in Japanese. `GlossaryPolishingWordsTest` checks the retired words.

`delete` matches the existing `delete` resource in each locale. `voice note` matches `quick_tile_label`. `advanced` matches `settings_more_advanced_title`. The other rows are new.

---

## Notes for whoever writes a locale

| Idea | What it means | Watch for |
|---|---|---|
| note | One saved dictation. | Not "message" and not "memo". |
| recording | The audio before it becomes text. | A note can exist without its recording. |
| pin | Keep a note at the top of History. | Not "favourite" and not "attach". |
| speech | How the words are recognised, on the phone, on the user's server or with a connected provider. | Not "voice commands". That is part of Typing. |
| polishing | Runs on every take and tidies the words: punctuation, filler, fixes. | Must not read as erase, shine or beautify. |
| writing | Runs only when asked: voice commands and Shape your thoughts rewrite or draft. | Must differ from Typing in every locale. |
| typing | Where words go outside the app: voice keyboard, floating mic, snippets, dictionary. | Not "keyboard layout". |
| polished in a chosen language | Polishing whose result is written in a language the user picks. | Say "Polish and write in <language>" for the action and "Polished, written in <language>" for the result. Never "in another language" or "into", which reads as turning text from one language into another. `LanguageNeutralWordingTest` pins the seven strings. |
| delete | Remove for good. | Pick the word the phone's own apps use for permanent removal. |
| status board | The top Settings screen: one row per step with its current choice. | Short enough for a row title. |
| My GPU server | The server the user pairs with a setup code. One name on every screen: First Run, Settings, More, Flows, notices and the status lines. | Not "GPU server", "Paired server" or "My server" in a label. "Your server" stays for a connection on the user's own network. In a sentence, "your server" is fine. Lower case after a preposition where the language needs it ("mi servidor GPU"). |
| voice note | A take started from the Quick Settings tile, the home screen widget or the Voice note launcher shortcut. | Same word as the `quick_tile_label` string in every locale. |
| writing connection | The connection that Voice commands and Shape your thoughts use. | Not "text model", "text connection" or "text service". Polishing has its own connections. |
| detect automatically | The language choice that lets the model decide. | One phrase on Home, Settings and the share sheet. The keyboard key may say "Auto" because it is a few characters wide. |
| private session | A take that is not saved to history or synced, set on the Recorder. Its audio still reaches a speech service or server unless that speech step skips private sessions, so never write that it is not sent. | Never "private take" in a label or a trace line. |
| shared audio | The notes made from a voice note shared in from another app, and the filter chip that lists them. | The chip is hidden when Share audio in is off. Other chips on Notes: All, Pinned, Meetings. |
| advanced | The one Settings page that lists every expert screen: the flows, models on this phone, connections, My GPU server, usage and writing ([simple-by-default](designs/simple-by-default.md)). | One word for the row, the page title and every pointer to it, such as "Change it in Advanced". Not "Expert", "Developer" or "More options". |
| service | A company's speech or text service that the user reaches with their own key, as the simple pages name it ("Private sessions are not sent to this service"). | The simple word for what Advanced calls a connection. Not "provider" on a simple page. "Connection" stays the word for the saved entry in Advanced. |
| backup (of speech) | This phone taking over when the chosen service or server cannot answer ("Add this phone as a backup"). | Not the word of "Backup & restore", which is a copy of your data. Pick the word for a stand in, and keep the two apart in every locale. |

---

## One name for each server

Say **My GPU server** for the paired server in every label, notice and status line, including the First Run choice and the voice command lines. The words "GPU server" alone name the kind of server in a sentence ("Pair a GPU server") and in the stored trace names that code compares. Say "your server" only for a connection you added on your own network, and name the pairing token (never an API key) in GPU server errors.
