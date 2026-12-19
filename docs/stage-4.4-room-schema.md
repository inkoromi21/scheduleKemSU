# Этап 4.4. Схема университетской базы Room v8

**Результат.** Подготовлены 19 Entity, четыре DAO, изолированная база в памяти и экспорт Room Compiler. Повторная генерация дала те же файлы. Сравнение на SQLite подтвердило сохранность 63 эталонных строк при загрузке в пустую схему v8. Проверки Gradle и запуск на Android в этом окружении заблокированы. Миграция 7 → 8 не реализована и не запускалась.

Рабочая цепочка по-прежнему ведёт от `LocalData` через `UniversityStorage` к `UniversityScheduleDb` версии **7**. Рабочий файл через Room не открывался. Отправная точка Git — `fdac216` с уже присутствующими изменениями этапов 4.1–4.3. Сравнение текущих правок с индексом показало, что существующие исходники, тесты и оба эталонных SQL-файла не изменились.

Основания — [аудит](stage-4.1-storage-audit.md), [эталон v7](stage-4.2-storage-baseline.md) и [стабилизация хранилища](stage-4.3-storage-stabilization.md).

## 1. Сборка

| Компонент | Решение |
|---|---|
| Kotlin, AGP, Gradle | Оставлены 2.2.10, 9.4.1 и 9.6.0. Сохранены настройки внешнего Kotlin Android и прежнего DSL. |
| JDK и Android | JDK 21.0.12.1, цель Java/Kotlin 17, minSdk 24, targetSdk 36, compileSdk 37. |
| KSP | Стабильная [2.2.10-2.0.2](https://central.sonatype.com/artifact/com.google.devtools.ksp/symbol-processing-api/2.2.10-2.0.2) соответствует версии Kotlin проекта. Проверена генерация через KSP2 из локального кэша. KAPT не используется. |
| Room | Стабильная [2.7.1](https://developer.android.com/jetpack/androidx/releases/room#2.7.1) для runtime, compiler и testing. Ветка 2.7 поддерживает KSP2. В ней API KTX уже входят в runtime. Имеющаяся зависимость корутин 1.10.2 сохранена. |
| Варианты | Runtime и KSP общие для Debug, StorageCheck и Release. Room Testing добавлен только в `androidTestImplementation`. Изолированный тестовый APK по-прежнему использует суффикс `.storagecheck`. |

Выбор версий позволил выполнить реальную генерацию установленными инструментами без обновления остальных компонентов. Совместимость плагина с задачами AGP остаётся проверить через Gradle. Локальный кэш не содержит Room Testing. При первом запуске на Mac нужен доступ к репозиториям Gradle.

## 2. Файлы

Изменены корневой `build.gradle.kts` и `app/build.gradle.kts`. Версия плагина объявлена в корне. Модуль подключает плагин, три зависимости, аргумент KSP `room.schemaLocation` и каталог схем в тестовые assets. Все варианты используют одну модель и общий экспорт.

Добавлены следующие файлы в `app/src/main/java/ru/schedulekemsu/app/room/`.

| Файл | Содержание |
|---|---|
| `DirectoryEntities.kt` | Семь таблиц справочников |
| `CalendarEntities.kt` | Четыре таблицы учебного календаря |
| `ScheduleEntities.kt` | Четыре таблицы расписаний |
| `SyncEntities.kt` | Четыре таблицы обновлений и синхронизации |
| `UniversityDaos.kt` | DirectoryDao, CalendarDao, ScheduleDao, SyncDao |
| `UniversityRoomDatabase.kt` | База, фабрика в памяти, создание триггеров и начальной строки |

Остальные новые файлы:

- `app/schemas/ru.schedulekemsu.app.room.UniversityRoomDatabase/8.json` — результат Room Compiler. Идентификатор схемы `b58c876a4960ac74acf484e645699262`.
- `app/src/androidTest/java/ru/schedulekemsu/app/RoomSchemaTest.kt` — 11 тестов с отдельной базой на каждый тест.
- `tools/test_room_v8.py` — четыре проверки экспорта на SQLite.
- `docs/stage-4.4-room-schema.md` — этот отчёт.

Сгенерированные Kotlin-реализации не включены в исходники. Два запуска KSP в разных каталогах дали побайтово одинаковые `UniversityRoomDatabase_Impl`, четыре `*_Impl` для DAO и `8.json`. SHA-256 файла схемы — `10bbe33eaa3d190bd4c045443090fff3eb16e946d0fa618e1c9769fc7dbe0089`.

## 3. Все таблицы v8

Имена и порядок **92 столбцов** сохранены. В таблице ниже I означает SQLite INTEGER, T означает TEXT, знак вопроса допускает NULL. Без вопроса действует NOT NULL. Знак равенства указывает единственные два SQL DEFAULT. PK и U обозначают соответственно первичный и уникальный ключи. Полные определения и точные имена индексов находятся в [8.json](../app/schemas/ru.schedulekemsu.app.room.UniversityRoomDatabase/8.json).

| Таблица и Entity | Назначение | Столбцы в порядке v7 | Ключи |
|---|---|---|---|
| institute / InstituteEntity | Институт, включая пока неизвестное имя | id I, name T? | PK id |
| department / DepartmentEntity | Кафедра | local_id I, eios_id I?, name T, institute_id I? | PK local_id, U eios_id |
| program / ProgramEntity | Программа обучения | local_id I, eios_id I?, name T, institute_id I? | PK local_id, U eios_id |
| entity / DirectoryEntryEntity | Названия и ключи поиска групп, преподавателей, аудиторий | kind T, id I, name T, name_key T | PK (kind,id) |
| study_group / StudyGroupEntity | Карточка группы | id I, kind T='GROUP', institute_id I?, program_id I?, course I?, study_form T? | PK id |
| teacher / TeacherEntity | Связь преподавателя с кафедрой | id I, kind T='TEACHER', department_id I? | PK id |
| subgroup / SubgroupEntity | Справочник подгрупп | local_id I, group_id I, eios_id I?, name T? | PK local_id, U (group_id,eios_id), U (group_id,local_id) |
| academic_period / AcademicPeriodEntity | Исторические и текущие границы | key T, semester_id I?, first_day I?, last_day I? | PK key |
| academic_week / AcademicWeekEntity | Номер недели и внешний ID | period_key T, number I, eios_id I? | PK (period_key,number), U (period_key,eios_id) |
| observed_academic_week / ObservedWeekEntity | Наблюдение на день | day I, number I?, parity T? | PK day |
| observed_academic_period / ObservedPeriodEntity | Единственный активный период | id I, period_key T, observed_day I, first_day I, last_day I | PK id |
| schedule / ScheduleEntity | Снимок владельца за период или неделю | id I, kind T, owner_id I, period_key T, slice T, parity T?, anchor_day I?, anchor_week I?, source_week_id I?, received_at I, saved_at T | PK id, U (kind,owner_id,period_key,slice) |
| schedule_day / ScheduleDayEntity | Загруженный день, включая пустой | schedule_id I, weekday I, name T | PK (schedule_id,weekday) |
| lesson / LessonEntity | Занятие и участники, возможны общие ссылки | id I, merge_key T?, number I, time T, parity T, subject T, room T?, lesson_type T?, first_week I?, last_week I?, group_id I?, teacher_id I?, subgroup_id I? | PK id, U merge_key |
| schedule_lesson / ScheduleLessonEntity | Позиция и детали занятия в расписании | schedule_id I, weekday I, position I, lesson_id I, details T, teacher_name T?, group_name T?, period_type T?, audience T? | PK (schedule_id,weekday,position) |
| directory_refresh / DirectoryRefreshEntity | Завершение обновления справочника | catalog T, completed_at I | PK catalog |
| university_schedule_failure / ScheduleFailureEntity | Неудавшиеся срезы | kind T, owner_id I, period_key T, slice T | PK (kind,owner_id,period_key,slice) |
| university_sync_progress / SyncProgressEntity | Результаты задач по периоду | period_key T, task T, result T? | PK (period_key,task) |
| university_sync_state / SyncStateEntity | Текущий запуск и время завершения | id I, last_completed_at I?, run_key T?, period_key T?, started_at I? | PK id |

Локальные ID и ссылки на них, а также временные метки хранятся как Kotlin Long. Внешние числовые идентификаторы, дни и номера недель соответствуют Int действующей модели. Часовой пояс и формат `saved_at` не преобразуются. Строки `kind`, `catalog` и `parity` сохраняют имена перечислений v7, включая `ROOM` и допустимый для занятия `BOTH`. Слой БД сохраняет исходные значения без преобразования в ordinal. Срез без конкретной недели имеет ключ пустой строки. Поле `audience` сохраняет старый текст без повторной сериализации. Дополнительные TypeConverter не нужны. Связи, дни и занятия остаются реляционными.

## 4. Сравнение с SQLite v7

### Связи

Все 17 внешних ключей совпадают по составу и действиям. Везде действует ON UPDATE NO ACTION. По умолчанию ON DELETE NO ACTION. Только последние две связи с пометкой CASCADE удаляют дочерние строки.

| Дочерняя таблица | Ссылки |
|---|---|
| department, program | Каждая institute_id → institute.id |
| study_group | institute_id → institute.id, program_id → program.local_id, (kind,id) → entity(kind,id) |
| teacher | department_id → department.local_id, (kind,id) → entity(kind,id) |
| subgroup | group_id → study_group.id |
| academic_week | period_key → academic_period.key |
| schedule | period_key → academic_period.key, (kind,owner_id) → entity(kind,id) |
| lesson | group_id → study_group.id, teacher_id → teacher.id, (group_id,subgroup_id) → subgroup(group_id,local_id) |
| schedule_day | schedule_id → schedule.id **CASCADE** |
| schedule_lesson | lesson_id → lesson.id, (schedule_id,weekday) → schedule_day(schedule_id,weekday) **CASCADE** |

У остальных таблиц ссылок нет. Наблюдаемый период и синхронизация по-прежнему могут существовать до загрузки соответствующего расписания. Удаление среза сохраняет общие занятия.

### Исчерпывающий перечень структурных различий

1. Версия 8 и служебная `room_master_table` с идентификатором схемы. Метаданные Room создаются самой библиотекой. Временные служебные объекты отслеживания изменений не входят в 19 прикладных таблиц.
2. Все 13 одиночных PK объявлены NOT NULL. У 11 INTEGER PRIMARY KEY (institute, department, program, study_group, teacher, subgroup, schedule, lesson, observed_academic_week, observed_academic_period, university_sync_state) это явное описание уже существующей связи с rowid. AUTOINCREMENT не добавлен. У двух TEXT PRIMARY KEY (`academic_period.key` и `directory_refresh.catalog`) ограничение стало строже. SQLite v7 могла принять NULL. Перед переносом нужен отдельный контроль обеих таблиц. При обнаружении таких строк следует остановить перенос с сохранением исходной базы и согласовать способ восстановления. Подстановка вымышленных ключей и пропуск строк недопустимы.
3. Семь табличных UNIQUE из раздела 3 стали именованными уникальными индексами `index_<таблица>_<столбцы>`. Состав, порядок и поведение NULL совпадают. Родительский уникальный индекс subgroup(group_id,local_id) должен существовать до вставки зависимых строк lesson.
4. Сохранены четыре индекса `program_name(institute_id,name)`, `entity_name(kind,name_key)`, `schedule_received(kind,owner_id,received_at DESC)`, `schedule_lesson_entry(lesson_id)`. Добавлены девять неуникальных индексов на дочерние столбцы FK для поиска зависимых строк без полного сканирования. Это department(institute_id), study_group(institute_id), study_group(program_id), study_group(kind,id), teacher(department_id), teacher(kind,id), schedule(period_key), lesson(group_id,subgroup_id) и lesson(teacher_id). Всего в экспорте 20 явных индексов. Цена — дополнительное место и обслуживание при записи.
5. Room не выражает произвольные CHECK через Entity. Восемь проверок перенесены в 12 триггеров, по два на каждую таблицу из списка ниже. В JSON нет ни триггеров, ни начальной строки состояния. Их проверяет отдельный тест создания базы. Кавычки вокруг имён, IF NOT EXISTS, явные NO ACTION и запись PK отдельной конструкцией не меняют семантику SQL.

| Таблица | Условия в AFTER INSERT и AFTER UPDATE |
|---|---|
| study_group | kind = 'GROUP', course > 0 |
| teacher | kind = 'TEACHER' |
| academic_period | first_day ≤ last_day |
| observed_academic_week | number > 0, parity входит в EVEN и ODD |
| observed_academic_period | id = 1 |
| university_sync_state | id = 1 |

`WHEN NOT (...)` разрешает неопределённый результат для допустимых NULL. AFTER видит фактический rowid. `RAISE(ABORT)` отменяет весь нарушивший условие SQL-оператор. Код ошибки триггера отличается от нативного CHECK. В частности, принудительный ABORT не следует считать эквивалентом CHECK для INSERT OR IGNORE. Для этих операций DAO не используют IGNORE. На этапе переноса нужно установить триггеры отдельно, так как Room не запускает callback создания при обычном обновлении и не проверяет триггеры по identityHash. В новой пустой базе создаётся строка `university_sync_state(id=1)`. Существующее состояние при переносе следует сохранить целиком.

## 5. Жизненный цикл и DAO

Фабрика `UniversityRoomDatabase.inMemory(context)` принимает только контекст и не принимает путь к файлу. Каждый вызов создаёт независимый экземпляр. В тестах владелец закрывает его в `@After`, курсоры и потоки закрываются через `use`. В приложении нет вызовов фабрики, второго помощника для рабочего файла, destructive fallback или автоматического перехода версии.

- **DirectoryDao** записывает справочные строки, читает институт, список по типу и группы института. Обновление по PK сохраняет дочерние связи. В таблицах с дополнительными уникальными идентификаторами для новых строк применяется обычный INSERT с ошибкой при конфликте.
- **CalendarDao** сохраняет периоды и недели, отдельно читает и обновляет наблюдения.
- **SyncDao** хранит отметки обновления, ошибки и прогресс, читает и обновляет существующую строку состояния.
- **ScheduleDao** читает снимки по убыванию received_at и id, дни, позиции и занятия. `saveSlice` в одной транзакции сравнивает время по полному ключу. Более старый срез отклоняется. Равный или новый заменяет только совпавший срез. При ошибке вставки восстанавливаются прежние дни и ссылки. Родители не записываются через REPLACE.

DAO используют suspend для операций по запросу. Существующий контракт `UniversityStorage` синхронный и вызывается на IO. Подписки Flow сейчас не нужны. Внешняя транзакция `withTransaction` может охватывать несколько DAO. Распределение ID, поиск общих занятий, удаление только освободившихся занятий, объединение периодов, фильтрация, сборка доменных моделей, выборочная очистка и подключение полноценного адаптера остаются на этапы 4.6–4.7. Базовый `saveSlice` получает уже согласованные ID и только новые занятия.

## 6. Проверки

| Проверка | Результат в этой среде |
|---|---|
| KSP2 CLI + Room Compiler 2.7.1 | Два успешных запуска, сначала пакет Room, затем все основные исходники. Генерация пяти Kotlin-файлов и JSON без диагностик. |
| Kotlin 2.2.10 и JDK 21, цель 17 | Скомпилированы основные исходники вместе с результатом KSP и имеющимися BuildConfig Debug, StorageCheck и Release, а также unit- и Android-тесты. Использован локальный classpath. Осталось прежнее предупреждение LocalData.kt о создании Json. |
| `python3 tools/test_storage_v7.py -v` | 5/5, эталон v7 неизменён |
| `python3 tools/test_room_v8.py -v` | 4/4. Проверены таблицы, порядок столбцов, типы, значения по умолчанию, NULL, PK, FK, индексы с направлениями, 63 строки, integrity_check, foreign_key_check, отказы, каскады и откат. |
| JUnitCore с Debug и StorageCheck | В обоих запусках 153/169. Имена всех 16 падений и первые строки ошибок совпали с предыдущим запуском в этом окружении. Четыре известных сбоя BrowserSessionTest и LoginContractTest плюс 12 отказов локальных сокетов NegotiatedLoginTest и OkHttpServerTest. На Mac до 4.4 было 165/169 для каждого варианта. |
| Дополнительный локальный прогон на JVM | 37/37 прежних проверок и 11/11 новых. Временные реализации Android API и SQLite JDBC вне репозитория. Для новых тестов выполнялись реальные сгенерированные DAO, Room Runtime и callback. Этот прогон не проверяет реализацию Android SQLite, устройство, Android Keystore и упаковку APK. |
| Gradle и ADB | Сборки APK, разрешение всех Gradle-зависимостей, задачи KSP в AGP, штатные unit-тесты Gradle и 48 тестов на эмуляторе не подтверждены. |

Wrapper получил `Operation not permitted` при открытии `gradle-9.6.0-bin.zip.lck`. При запуске дистрибутива с отдельным GRADLE_USER_HOME отказал сокет FileLockContentionHandler ещё до конфигурации проекта. ADB не смог открыть локальный listener на порту 5037.

Новые Android-тесты проверяют создание и версию, начальное состояние, сравнение строк двух независимых баз, все восемь условий на вставке и обновлении, допустимые NULL, составные ключи и каскады, запись связанных строк с нуля через DAO с ID больше Int, обновление справочника без потери потомков, периоды и синхронизацию, историю и пустые дни, приоритет свежести, откат среза и откат нескольких DAO. Тесты не используют реальный аккаунт или сеть.

### Проверка на Mac из корня проекта

Запустить Pixel 8 API 35. Команды для сборки и проверок разделены, чтобы известные сетевые сбои не прервали инструментальный прогон.

```bash
export ANDROID_HOME="$HOME/Library/Android/sdk"
"$ANDROID_HOME/platform-tools/adb" devices
./gradlew :app:kspDebugKotlin :app:kspStorageCheckKotlin :app:kspReleaseKotlin --rerun-tasks --console=plain
./gradlew :app:assembleDebug :app:assembleStorageCheck :app:assembleStorageCheckAndroidTest :app:assembleRelease --console=plain
shasum -a 256 app/schemas/ru.schedulekemsu.app.room.UniversityRoomDatabase/8.json
python3 tools/test_storage_v7.py -v
python3 tools/test_room_v8.py -v
./gradlew :app:testDebugUnitTest :app:testStorageCheckUnitTest --continue --console=plain
./gradlew :app:connectedStorageCheckAndroidTest --console=plain
```

Отдельный прогон 11 тестов Room при необходимости:

```bash
./gradlew :app:connectedStorageCheckAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=ru.schedulekemsu.app.RoomSchemaTest --console=plain
```

Ориентир на Mac — успешные сборки, неизменная схема, отсутствие новых сбоев сверх известных четырёх в каждом наборе из 169 и 48/48 инструментальных проверок. Это критерии проверки, фактического прогона 4.4 на Pixel пока нет.

## 7. Что остаётся для 4.5

После отдельного согласования проверить перенос на копиях эталона v7. До изменения схемы проверить целостность, внешние ключи, NULL в текстовых PK и диапазоны значений. Учесть новые объявления PK, уникальные и обычные индексы, порядок родителей и потомков, триггеры и сохранение действующей строки синхронизации. Сравнить каждое значение до и после, проверить открытие через Room, повторное открытие, откат при ошибке и сохранность исходного файла. Проверить старые пути обновления и обработку повреждений без автоматического удаления данных. Этап 4.5 не начат.

**Границы изменений.** Приложение продолжает использовать прежнюю SQLite v7. Защищённые файлы, авторизация, профиль, фото, настройки подгрупп, данные аккаунтов и временный механизм взаимодействия с ЭИОС от 19 декабря 2026 года не изменялись. Персональных и авторизационных данных в Room нет. Сетевые тесты не изменены и не отключены. Регрессия остаётся на этапе 6.5.
