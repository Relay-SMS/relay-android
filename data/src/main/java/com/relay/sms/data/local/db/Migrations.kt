/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.data.local.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.relay.sms.data.sms.canonicalTelephonyUri

/**
 * Room migrations for the SQLCipher-backed [AppDatabase].
 *
 * Each migration preserves user data — a row already imported into the previous schema must
 * remain readable byte-for-byte after the migration runs. New columns are nullable or
 * default-valued so legacy rows project cleanly.
 *
 * Les migrations sont **additives par défaut**, et l'étaient toutes jusqu'à la v9 : on ne
 * supprime ni ne renomme une colonne existante. [MIGRATION_8_9] est la première exception, et
 * elle doit rester rare — SQLite exigeant une recréation de table pour retirer un `NOT NULL`,
 * elle passe par un `DROP TABLE` qui cascaderait sur `messages` si les clés étrangères étaient
 * actives. Son KDoc détaille les trois précautions que cela impose ; les reprendre avant
 * d'écrire une seconde migration de ce type.
 *
 * SQLCipher caveat: `ALTER TABLE` runs through the cipher layer exactly like a normal SQL
 * statement — no special handling required. The migration is wrapped in a transaction by Room.
 */
object Migrations {

    /**
     * v1 → v2 (2026-05-15) — contextual reply feature (#8).
     *
     *  - Adds `messages.reply_to_message_id INTEGER` (nullable). Default NULL = "this message
     *    is not a reply", which matches both legacy rows and freshly imported ones from the
     *    system provider (Telephony.Sms has no concept of reply targeting).
     *  - Adds the matching index so a UI lookup "did anyone reply to this message?" stays cheap.
     *
     * No data migration: legacy rows simply carry NULL.
     */
    val MIGRATION_1_2: Migration = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE messages ADD COLUMN reply_to_message_id INTEGER")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_reply_to_message_id ON messages(reply_to_message_id)")
        }
    }

    /**
     * v2 → v3 (2026-05-16, v1.2.6 audit F2 idempotence retry).
     *
     *  - Adds `messages.mms_system_id INTEGER` (nullable). NULL for legacy rows; the new
     *    [com.relay.sms.data.mms.MmsSender] populates it after a successful writeback.
     *  - Adds the matching index so the retry-path lookup "previous mms_system_id for this
     *    Room message" stays O(log n).
     *
     * Strictly additive — legacy rows are not touched.
     */
    val MIGRATION_2_3: Migration = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE messages ADD COLUMN mms_system_id INTEGER")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_mms_system_id ON messages(mms_system_id)")
        }
    }

    /**
     * v3 → v4 (2026-05-16, v1.3.0).
     *
     *  - Ajoute `messages.reaction_emoji TEXT` (nullable). NULL pour les legacy rows.
     *  - Pas d'index — la colonne n'est jamais filtrée. L'index `index_messages_date`
     *    nécessaire à l'auto-purge a été extrait dans une migration v4→v5 dédiée pour
     *    absorber proprement les users qui ont reçu un build v1.3.0 intermédiaire avec
     *    schema v4 sans cet index.
     *
     * Strictement additive — `ALTER TABLE ADD COLUMN`, aucune row touchée.
     */
    val MIGRATION_3_4: Migration = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE messages ADD COLUMN reaction_emoji TEXT")
        }
    }

    /**
     * v4 → v5 (2026-05-16, v1.3.0 audit P1).
     *
     *  - Crée `index_messages_date` pour que l'auto-purge `WHERE date < cutoff` (tick
     *    `TelephonySyncWorker`) ne fasse plus de full scan SQLCipher (~1 s sur 50 k rows
     *    chiffrés). L'index composite existant `(conversation_id, date)` est inopérant ici
     *    puisque la purge est inter-conversations.
     *  - `IF NOT EXISTS` rend l'opération idempotente : un user qui aurait reçu une variante
     *    intermédiaire ayant déjà créé cet index voit la migration ne rien faire, sans crash.
     *
     * Strictement additive — pas de row touchée.
     */
    val MIGRATION_4_5: Migration = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_date ON messages(date)")
        }
    }

    /**
     * v5 → v6 (2026-05-17, v1.3.7 G4 audit).
     *
     * **Cleanup uniquement** — drop la table `conversation_overrides` (entity + DAO existaient
     * mais aucun consommateur métier ; vérifié par grep transversal v1.3.5 → v1.3.7). La table
     * était vide pour 100 % des utilisateurs (jamais d'INSERT du côté code), donc le DROP ne
     * supprime aucune donnée utilisateur. Si la table a été créée par Room sur une version
     * antérieure (ce qui est le cas pour tout install ≥ v1.0), elle est nettoyée ; sinon
     * `IF EXISTS` rend l'opération idempotente sur les rares installations où elle aurait été
     * absente (Room compatible mode, builds custom).
     *
     * Pas de rollback nécessaire — la table était déjà invisible côté code Kotlin (entity et
     * DAO sont supprimés dans le même commit v1.3.7).
     */
    val MIGRATION_5_6: Migration = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP TABLE IF EXISTS conversation_overrides")
        }
    }

    /**
     * v6 → v7 (2026-05-22, v1.11.0) — apparence par contact (Sujet 5).
     *
     *  - Ajoute `conversations.bubble_color_argb INTEGER` (nullable). NULL pour
     *    les legacy rows = utilise le bleu marque par défaut pour la bulle
     *    sortante. L'user choisit une couleur dans la palette WCAG-safe via
     *    le dialog "Personnaliser apparence".
     *  - Ajoute `conversations.avatar_uri TEXT` (nullable). NULL = fallback à
     *    l'avatar contact Android natif. URI `content://` persistée via
     *    `takePersistableUriPermission` au pick.
     *
     * Strictement additive — `ALTER TABLE ADD COLUMN` × 2, aucune row touchée.
     * Downgrade v7 → v6 safe : Room ignore les colonnes inconnues, données
     * préservées dans la DB tant qu'on ne ré-écrit pas la row.
     *
     * **NOTE atomicité** (v1.11.0 audit SEC-V7) : `ALTER TABLE ADD COLUMN`
     * n'est PAS idempotente en SQLite (pas de `IF NOT EXISTS` pour cette
     * directive). Room wrappe le `migrate()` entier dans une transaction
     * SQLite via `db.beginTransaction()` / `setTransactionSuccessful()`. Si
     * le process est killé entre les deux `execSQL`, SQLite rollback la
     * transaction (WAL) — la version reste 6 et la migration sera ré-exécutée
     * intégralement au prochain démarrage. Re-exécution partielle impossible.
     * NE PAS ajouter de guard `IF NOT EXISTS` ici (syntax-error garantie).
     */
    val MIGRATION_6_7: Migration = object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE conversations ADD COLUMN bubble_color_argb INTEGER")
            db.execSQL("ALTER TABLE conversations ADD COLUMN avatar_uri TEXT")
        }
    }

    /**
     * v7 → v8 (2026-09-07, v1.27.11) — **normalise `messages.telephony_uri`**, et supprime les
     * doublons que sa divergence de forme a produits. Aucun changement de schema : c'est une
     * migration de DONNEES.
     *
     * # Le defaut, reproduit avant d'etre corrige
     *
     * Selon la version d'Android, `ContentResolver.insert` rend `content://sms/sent/<id>`
     * (mesure : Galaxy S9 / Android 10) ou `content://sms/<id>` (Galaxy S24 / Android 16).
     * `TelephonyReader` enregistrait la forme rendue, telle quelle, pour tout message que
     * Relay ecrit lui-meme ; l'import depuis le systeme, lui, a toujours construit la forme
     * canonique. L'index `UNIQUE(telephony_uri)` compare des CHAINES : les deux ecritures
     * designant la meme ligne systeme ne se rencontraient jamais. Une resynchronisation
     * complete — le bouton « Resynchroniser », qui remet le curseur a zero — reimportait donc
     * chaque message ecrit par l'application **en double**.
     *
     * # Pourquoi supprimer, et laquelle des deux lignes
     *
     * Normaliser sans supprimer violerait l'index des la premiere collision, et la migration
     * echouerait — la base resterait en v7 a chaque demarrage. On supprime donc d'abord.
     *
     * **La ligne conservee est celle que l'APPLICATION a ecrite**, celle qui porte le dossier,
     * et jamais celle venue de l'import. Ce n'est pas arbitraire : elle seule porte la reaction
     * emoji, la citation (`reply_to_message_id`), le favori, l'etat d'envoi et l'identifiant
     * MMS. Elle appartient surtout a la conversation d'ORIGINE — qui peut etre dans le coffre,
     * la ou son jumeau importe se serait pose en clair. Conserver l'import aurait donc pu sortir
     * un message du coffre.
     *
     * # v1.28.1 (revue externe !38458, 3e passe) — on ne supprime plus sans preuve
     *
     * La v1.27.11 supprimait TOUTE ligne portant l'URI canonique, sans comparer un seul champ.
     * Elle tenait pour acquis qu'une collision est un doublon. Elle ne l'est pas toujours : la
     * restauration d'avant la v1.27.10 recopiait les `telephony_uri` du telephone SOURCE, et
     * `content://sms/42` designe un message ici et un autre la-bas. Une base pouvait donc porter
     * legitimement, sous cette URI, un message n'ayant rien a voir avec celui qu'on normalise —
     * et la migration l'effacait, definitivement.
     *
     * La suppression est desormais conditionnee a l'egalite de l'adresse, du corps, de la date,
     * du sens, du type **et de la conversation**. Ce qui ne se prouve pas **n'est pas touche du
     * tout** : ni supprime, ni normalise. La ligne garde sa forme a dossier, que
     * `SystemCopyEraser.canonicalUri` sait de toute facon normaliser a la lecture ; le seul cout
     * est un doublon possible a la resynchronisation, jamais une donnee perdue.
     *
     * ⚠ **Une premiere version de ce correctif mettait la liaison en collision a `NULL`. C'etait
     * un defaut, trouve en relecture externe le 2026-09-08.** `NULL` ne veut pas dire « liaison
     * incertaine » dans cette base : il veut dire « ce message n'a jamais eu de copie systeme »,
     * et `SystemCopyEraser.erase` en conclut `true`, c'est-a-dire « rien ne survit ». Effacer une
     * liaison LEGITIME aurait donc fait declarer partie une copie systeme bien vivante — et
     * rouvert, par la migration, exactement la fuite que la v1.28.1 corrige par ailleurs.
     *
     * La conversation entre dans la preuve pour une raison distincte : deux copies identiques
     * peuvent vivre l'une dans le coffre et l'autre en clair. Les fusionner reviendrait a choisir
     * a l'aveugle laquelle des deux visibilites survit, et laisserait la conversation perdante
     * avec un apercu et un compteur faux.
     *
     * ⚠ Cette correction ne repare que les bases encore en v7 ou anterieures. Une base deja
     * passee en v8 par la v1.27.11 ou la v1.28.0 a subi l'ancienne regle ; rien dans le schema
     * ne permet de savoir ce qui a ete efface, ni de le rendre.
     *
     * # Pourquoi une boucle Kotlin plutot qu'un `UPDATE` unique
     *
     * La forme canonique se calcule par une regle — cf. [canonicalTelephonyUri] — qui s'ecrit
     * mal en SQLite et se relit encore plus mal. La boucle porte sur les seules lignes au
     * format `content://…/<dossier>/<id>`, qui sont peu nombreuses au regard de la table, et
     * Room execute deja tout `migrate()` dans une transaction : soit l'ensemble passe, soit
     * rien ne bouge et la migration sera rejouee au prochain demarrage.
     */
    val MIGRATION_7_8: Migration = object : Migration(7, 8) {
        override fun migrate(db: SupportSQLiteDatabase) {
            val aNormaliser = mutableListOf<Pair<Long, String>>()
            db.query(
                "SELECT id, telephony_uri FROM messages " +
                    "WHERE telephony_uri IS NOT NULL AND telephony_uri LIKE 'content://%/%/%'",
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val uri = cursor.getString(1) ?: continue
                    val canonique = canonicalTelephonyUri(uri)
                    if (canonique != uri) aNormaliser += id to canonique
                }
            }
            for ((id, canonique) in aNormaliser) {
                // 1. Le vrai jumeau — meme adresse, meme corps, meme date, meme sens, meme type —
                //    s'efface AVANT la normalisation, sans quoi l'index UNIQUE refuse. `IS`
                //    plutot que `=` : comparaison sure meme sur une colonne nulle.
                db.execSQL(
                    """
                    DELETE FROM messages
                     WHERE telephony_uri = ? AND id <> ?
                       AND EXISTS (
                           SELECT 1 FROM messages src
                            WHERE src.id = ?
                              AND src.address   IS messages.address
                              AND src.body      IS messages.body
                              AND src.date      IS messages.date
                              AND src.direction IS messages.direction
                              AND src.type      IS messages.type
                              AND src.conversation_id IS messages.conversation_id)
                    """.trimIndent(),
                    arrayOf<Any>(canonique, id, id),
                )
                // 2. La normalisation n'a lieu que si la place est LIBRE. Si une ligne porte
                //    encore l'URI canonique, c'est qu'elle n'a pas ete prouvee identique : on ne
                //    lui prend pas sa liaison et on ne la detruit pas. Cette ligne-ci gardera sa
                //    forme a dossier, que la lecture normalise de toute facon.
                db.execSQL(
                    """
                    UPDATE messages SET telephony_uri = ?
                     WHERE id = ?
                       AND NOT EXISTS (
                           SELECT 1 FROM messages autre
                            WHERE autre.telephony_uri = ? AND autre.id <> ?)
                    """.trimIndent(),
                    arrayOf<Any>(canonique, id, canonique, id),
                )
            }
        }
    }

    /**
     * v8 → v9 (2026-09-09, v1.28.3) — **`conversations.thread_id` devient nullable**, et toute
     * sentinelle « pas de fil système » devient `NULL`.
     *
     * # Le défaut
     *
     * `thread_id` porte un index UNIQUE, et les deux chemins qui créent une conversation sans
     * fil système — la composition (`findOrCreate`) et la réception (`ensureConversation`) —
     * y écrivaient tous deux `0L`. La seconde conversation locale entrait donc en conflit sur
     * l'index, et `OnConflictStrategy.REPLACE` **supprime** la ligne en conflit avant d'insérer
     * la nouvelle : la première conversation disparaissait, ses messages et ses pièces jointes
     * partant avec elle par `ForeignKey.CASCADE`. Reproduit sur émulateur par la relecture
     * externe (F01) avec deux brouillons créés d'affilée.
     *
     * `NULL` est la réponse juste plutôt qu'une sentinelle mieux choisie : SQLite tient deux
     * `NULL` pour distincts sous un index UNIQUE, donc autant de conversations sans fil système
     * que nécessaire coexistent, et l'absence de valeur cesse d'être codée par une valeur.
     *
     * # Pourquoi elle enfreint la règle « additive » du fichier
     *
     * SQLite ne sait pas retirer un `NOT NULL` d'une colonne : il faut recréer la table. C'est
     * la seule migration du projet à le faire, et elle prend donc trois précautions que les
     * autres n'ont pas besoin de prendre :
     *
     *  - **La cascade.** `messages.conversation_id` référence `conversations(id)` en CASCADE.
     *    Si les clés étrangères étaient actives, le `DROP TABLE` ci-dessous exécuterait un
     *    `DELETE FROM` implicite et **effacerait tous les messages**. Room n'active
     *    `PRAGMA foreign_keys` que dans `onOpen`, donc après les migrations — mais cela ne se
     *    suppose pas : `MigrationTest.migrateAll_v1ToCurrent_preservesUserData` insère un
     *    message avant de migrer et échouerait si la cascade se déclenchait.
     *  - **Les identifiants.** `id` est recopié tel quel, jamais régénéré : les
     *    `messages.conversation_id` déjà écrits doivent continuer de désigner la même
     *    conversation. L'`AUTOINCREMENT` est conservé pour que `sqlite_sequence` ne réattribue
     *    pas un identifiant déjà utilisé par des lignes supprimées.
     *  - **Les index.** `DROP TABLE` les emporte ; les quatre sont recréés à l'identique, sous
     *    les noms que Room attend (`runMigrationsAndValidate` refuserait le moindre écart).
     *
     * # La conversion
     *
     * `thread_id <= 0 → NULL` couvre les deux sentinelles qui ont existé : le `0L` de la
     * composition et de la réception, et les valeurs négatives que `BackupService` fabriquait
     * depuis la v1.15.2 pour contourner ce même piège sur le chemin de la restauration. Aucune
     * collision n'est possible en chemin : l'index UNIQUE garantissait déjà l'unicité de ces
     * valeurs, et elles deviennent toutes `NULL`, que l'index ne compare pas entre eux.
     */
    val MIGRATION_8_9: Migration = object : Migration(8, 9) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `conversations_new` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `thread_id` INTEGER,
                    `addresses_csv` TEXT NOT NULL,
                    `display_name` TEXT,
                    `last_message_at` INTEGER NOT NULL,
                    `last_message_preview` TEXT,
                    `unread_count` INTEGER NOT NULL,
                    `pinned` INTEGER NOT NULL,
                    `archived` INTEGER NOT NULL,
                    `muted` INTEGER NOT NULL,
                    `in_vault` INTEGER NOT NULL,
                    `draft` TEXT,
                    `notification_channel_id` TEXT,
                    `bubble_color_argb` INTEGER,
                    `avatar_uri` TEXT
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO `conversations_new`
                    (id, thread_id, addresses_csv, display_name, last_message_at,
                     last_message_preview, unread_count, pinned, archived, muted, in_vault,
                     draft, notification_channel_id, bubble_color_argb, avatar_uri)
                SELECT
                    id,
                    CASE WHEN thread_id > 0 THEN thread_id ELSE NULL END,
                    addresses_csv, display_name, last_message_at,
                    last_message_preview, unread_count, pinned, archived, muted, in_vault,
                    draft, notification_channel_id, bubble_color_argb, avatar_uri
                  FROM `conversations`
                """.trimIndent(),
            )
            db.execSQL("DROP TABLE `conversations`")
            db.execSQL("ALTER TABLE `conversations_new` RENAME TO `conversations`")
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_conversations_thread_id` " +
                    "ON `conversations` (`thread_id`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_conversations_pinned_last_message_at` " +
                    "ON `conversations` (`pinned`, `last_message_at`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_conversations_archived` " +
                    "ON `conversations` (`archived`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_conversations_in_vault` " +
                    "ON `conversations` (`in_vault`)",
            )
        }
    }

    /**
     * v9 → v10 (2026-09-09, F20) — `scheduled_messages.claimed_at`.
     *
     * Retour à une migration **additive** : une seule colonne nullable, aucune recréation de
     * table, aucun index touché. Les lignes existantes projettent `NULL`, ce qui est exactement
     * la valeur voulue — cf. le KDoc du champ dans `ScheduledMessageEntity` : sur une ligne déjà
     * `SENDING`, `NULL` signifie « bail expiré », et c'est ce qui débloque les envois coincés en
     * vol par les versions précédentes plutôt que de les y laisser.
     */
    val MIGRATION_9_10: Migration = object : Migration(9, 10) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `scheduled_messages` ADD COLUMN `claimed_at` INTEGER")
        }
    }

    /**
     * v10 → v11 (2026-09-09, F23) — `messages.send_attempt`.
     *
     * Additive, `NOT NULL DEFAULT 0` : les lignes existantes sont toutes « tentative 0 », ce qui
     * est exactement leur état — aucune n'a été relancée sous une version qui comptait. Le
     * `defaultValue` est répété sur le `@ColumnInfo` de l'entité, sans quoi
     * `runMigrationsAndValidate` refuserait l'écart entre le schéma exporté et la table réelle.
     */
    val MIGRATION_10_11: Migration = object : Migration(10, 11) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `send_attempt` INTEGER NOT NULL DEFAULT 0")
        }
    }

    /**
     * v1.28.3 — groupes nommés : `conversations.custom_name TEXT`, nul sur l'existant. Additive.
     * Le nom choisi vit dans sa propre colonne parce que `display_name` est RÉÉCRITE par la
     * résolution des contacts (rattrapage à l'ouverture, changement de contact) : un nom posé
     * là aurait été effacé à la première synchronisation.
     */
    val MIGRATION_11_12: Migration = object : Migration(11, 12) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `conversations` ADD COLUMN `custom_name` TEXT")
        }
    }

    /**
     * v1.28.4 — `messages.hidden` : la sentinelle de réaction se déclare au lieu d'être reconnue à
     * sa forme. Le rattrapage marque les sentinelles existantes — une DERNIÈRE fois à leur forme,
     * et parmi les SMS seulement : un MMS de cette forme est un MMS restauré sans ses pièces
     * jointes, celui qu'il s'agit justement de rendre visible.
     */
    val MIGRATION_12_13: Migration = object : Migration(12, 13) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `hidden` INTEGER NOT NULL DEFAULT 0")
            db.execSQL(
                "UPDATE `messages` SET `hidden` = 1 " +
                    "WHERE `body` = '' AND `attachments_count` = 0 AND `reaction_emoji` IS NULL AND `type` = 0",
            )
        }
    }

    /**
     * v1.28.9 (F17) — `messages.mms_transaction_key TEXT`, nulle sur l'existant, et son index UNIQUE.
     * Additive. Aucun rattrapage n'est possible ni utile : la clé vient de la notification WAP-Push,
     * que rien ne conserve, et seuls les PDU téléchargés à partir de cette version la portent.
     */
    val MIGRATION_13_14: Migration = object : Migration(13, 14) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `mms_transaction_key` TEXT")
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_messages_mms_transaction_key` " +
                    "ON `messages` (`mms_transaction_key`)",
            )
        }
    }

    val MIGRATION_14_15: Migration = object : Migration(14, 15) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `conversations` ADD COLUMN `pinned_message_id` INTEGER")
            db.execSQL("ALTER TABLE `conversations` ADD COLUMN `pinned_message_at` INTEGER")
        }
    }

    /**
     * Slice 3 — `messages.client_message_id TEXT`, nulle sur l'existant, et son index UNIQUE.
     * Additive. Aucun rattrapage n'est possible ni utile : la clé n'existe que pour les envois
     * faits depuis un appareil lié à partir de cette version, et les lignes existantes n'en ont
     * jamais porté. SQLite admet plusieurs NULL sous un index unique.
     */
    val MIGRATION_15_16: Migration = object : Migration(15, 16) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `client_message_id` TEXT")
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_messages_client_message_id` " +
                    "ON `messages` (`client_message_id`)",
            )
        }
    }

    /**
     * Phase 2 — `scheduled_messages.client_message_id TEXT`, nulle sur l'existant, et son
     * index UNIQUE. Additive, même motif que la v15 → v16 sur `messages` : la clé
     * d'idempotence d'un envoi programmé depuis un appareil lié. Aucun rattrapage n'est
     * possible ni utile : la clé n'existe que pour les envois programmés depuis un appareil
     * lié à partir de cette version, et les lignes existantes n'en ont jamais porté. SQLite
     * admet plusieurs NULL sous un index unique.
     */
    val MIGRATION_16_17: Migration = object : Migration(16, 17) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `scheduled_messages` ADD COLUMN `client_message_id` TEXT")
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_scheduled_messages_client_message_id` " +
                    "ON `scheduled_messages` (`client_message_id`)",
            )
        }
    }

    /**
     * Client mode C2 — `messages.hub_message_id INTEGER`,
     * `conversations.hub_conversation_id INTEGER` et
     * `attachments.hub_attachment_id INTEGER` (tous nullables, chacun
     * avec son index UNIQUE) + trois tables neuves : `client_sync_state`
     * (mode + curseur par hub), `client_conversation_state` (frontière
     * de marche arrière par conversation) et `synced_contacts` (carnet
     * synchronisé, rempli en C4).
     *
     * Strictement additive : les lignes existantes projettent NULL sur
     * les trois colonnes (SQLite admet plusieurs NULL sous un index
     * unique, donc les lignes hub ne se gênent pas), et les trois
     * tables naissent vides. Les `CREATE TABLE` reprennent la forme
     * que Room génère pour les entités (colonnes, `NOT NULL`,
     * `PRIMARY KEY`) : `runMigrationsAndValidate` compare la table
     * réelle au schéma exporté et refuserait le moindre écart.
     *
     * Aucun rattrapage n'est possible ni utile : un identifiant hub
     * n'existe que pour les lignes synchronisées depuis un hub à
     * partir de cette version, et les lignes existantes n'en ont
     * jamais porté.
     */
    val MIGRATION_17_18: Migration = object : Migration(17, 18) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `hub_message_id` INTEGER")
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_messages_hub_message_id` " +
                    "ON `messages` (`hub_message_id`)",
            )
            db.execSQL("ALTER TABLE `conversations` ADD COLUMN `hub_conversation_id` INTEGER")
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_conversations_hub_conversation_id` " +
                    "ON `conversations` (`hub_conversation_id`)",
            )
            db.execSQL("ALTER TABLE `attachments` ADD COLUMN `hub_attachment_id` INTEGER")
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_attachments_hub_attachment_id` " +
                    "ON `attachments` (`hub_attachment_id`)",
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `client_sync_state` (
                    `hub_id` TEXT NOT NULL,
                    `mode` TEXT NOT NULL,
                    `global_last_message_id` TEXT NOT NULL,
                    `initial_sync_done` INTEGER NOT NULL,
                    `last_sync_at` INTEGER,
                    PRIMARY KEY(`hub_id`)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `client_conversation_state` (
                    `hub_conversation_id` INTEGER NOT NULL,
                    `min_synced_id` TEXT NOT NULL,
                    `history_complete` INTEGER NOT NULL,
                    PRIMARY KEY(`hub_conversation_id`)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `synced_contacts` (
                    `number` TEXT NOT NULL,
                    `display_name` TEXT NOT NULL,
                    `has_photo` INTEGER NOT NULL,
                    `photo_updated_at` INTEGER,
                    `avatar_local_path` TEXT,
                    `local_avatar` TEXT,
                    `local_avatar_baseline` TEXT,
                    PRIMARY KEY(`number`)
                )
                """.trimIndent(),
            )
        }
    }

    /**
     * Notes phase 1 — three new tables: `notes`, `note_messages`, `note_attachments`
     * (local-only notes, never in the system provider). Each table carries its UUID v4
     * column (the notes-backup dedup key) and the phase-2 sync columns (`hub_*` /
     * `client_*`), laid down now so no second migration is needed for sync.
     *
     * Strictly additive: the tables are born empty, no existing row is touched. The
     * `CREATE TABLE` statements repeat the form Room generates for the entities
     * (columns, `NOT NULL`, `DEFAULT`, `PRIMARY KEY`, foreign keys):
     * `runMigrationsAndValidate` compares the real tables against the exported schema
     * and would refuse the slightest gap — including the `DEFAULT ''` on
     * `note_messages.body` and the `DEFAULT 0` on the counters and flags, which the
     * entities declare via `@ColumnInfo(defaultValue = …)`.
     */
    val MIGRATION_18_19: Migration = object : Migration(18, 19) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `notes` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `uuid` TEXT NOT NULL,
                    `title` TEXT NOT NULL,
                    `created_at` INTEGER NOT NULL,
                    `updated_at` INTEGER NOT NULL,
                    `last_message_at` INTEGER,
                    `last_message_preview` TEXT,
                    `draft` TEXT,
                    `pinned` INTEGER NOT NULL DEFAULT 0,
                    `archived` INTEGER NOT NULL DEFAULT 0,
                    `bubble_color_argb` INTEGER,
                    `hub_note_id` INTEGER,
                    `client_note_id` TEXT
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_notes_uuid` " +
                    "ON `notes` (`uuid`)",
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_notes_hub_note_id` " +
                    "ON `notes` (`hub_note_id`)",
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_notes_client_note_id` " +
                    "ON `notes` (`client_note_id`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_notes_pinned_last_message_at` " +
                    "ON `notes` (`pinned`, `last_message_at`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_notes_archived` " +
                    "ON `notes` (`archived`)",
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `note_messages` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `uuid` TEXT NOT NULL,
                    `note_id` INTEGER NOT NULL,
                    `body` TEXT NOT NULL DEFAULT '',
                    `date` INTEGER NOT NULL,
                    `attachments_count` INTEGER NOT NULL DEFAULT 0,
                    `hub_note_message_id` INTEGER,
                    `client_message_id` TEXT,
                    FOREIGN KEY(`note_id`) REFERENCES `notes`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_note_messages_note_id_date` " +
                    "ON `note_messages` (`note_id`, `date`)",
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_note_messages_uuid` " +
                    "ON `note_messages` (`uuid`)",
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_note_messages_hub_note_message_id` " +
                    "ON `note_messages` (`hub_note_message_id`)",
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_note_messages_client_message_id` " +
                    "ON `note_messages` (`client_message_id`)",
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `note_attachments` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `uuid` TEXT NOT NULL,
                    `note_message_id` INTEGER NOT NULL,
                    `mime_type` TEXT NOT NULL,
                    `file_name` TEXT,
                    `size_bytes` INTEGER NOT NULL,
                    `local_uri` TEXT NOT NULL,
                    `width` INTEGER,
                    `height` INTEGER,
                    `duration_ms` INTEGER,
                    `hub_attachment_id` INTEGER,
                    FOREIGN KEY(`note_message_id`) REFERENCES `note_messages`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_note_attachments_note_message_id` " +
                    "ON `note_attachments` (`note_message_id`)",
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_note_attachments_uuid` " +
                    "ON `note_attachments` (`uuid`)",
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_note_attachments_hub_attachment_id` " +
                    "ON `note_attachments` (`hub_attachment_id`)",
            )
        }
    }

    /**
     * Round 35 — one nullable column on `conversations`:
     * `sticky_category TEXT`, the category the latest incoming message
     * earned at receive time (full body), stored by `MessageCategory`
     * name. Strictly additive: existing rows project NULL = no stored
     * category, live classification applies until the next incoming
     * message (or the one-shot backfill) files them.
     */
    val MIGRATION_19_20: Migration = object : Migration(19, 20) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `conversations` ADD COLUMN `sticky_category` TEXT")
        }
    }

    /**
     * Round 36 phase 2 (notes sync + message editing) — two columns
     * with defaults, both strictly additive:
     * - `note_messages.edited INTEGER NOT NULL DEFAULT 0` — true once
     *   the entry's text was edited; the thread renders an "Edited"
     *   marker, and the hub's edits collector watches it.
     * - `client_sync_state.note_last_message_id TEXT NOT NULL DEFAULT
     *   '0'` — the note cursor (max hub note-message id durably
     *   stored, same rule as `global_last_message_id`).
     */
    val MIGRATION_20_21: Migration = object : Migration(20, 21) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `note_messages` ADD COLUMN `edited` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `client_sync_state` " +
                    "ADD COLUMN `note_last_message_id` TEXT NOT NULL DEFAULT '0'",
            )
        }
    }

    /**
     * E2E encryption phase 1 — five new tables (`e2e_account`, `e2e_peers`,
     * `e2e_sessions`, `e2e_fragments`, `e2e_notices`) + three columns on
     * `messages` (`encrypted`, `decrypt_failed`, `ciphertext`).
     *
     * Strictly additive: the tables are born empty, and existing message rows
     * project the defaults (not encrypted, decryption not failed, no
     * ciphertext). The `CREATE TABLE` statements repeat the form Room
     * generates for the entities (columns, `NOT NULL`, `DEFAULT`,
     * `PRIMARY KEY`): `runMigrationsAndValidate` compares the real tables
     * against the exported schema and would refuse the slightest gap.
     *
     * Two deliberate divergences from the design doc's DDL (§8.1), both
     * forced by Room:
     * - `e2e_account` has no `CHECK (id = 1)`: Room cannot express a CHECK
     *   on an entity, so the single-row rule is enforced in code
     *   ([com.relay.sms.data.local.db.dao.E2eAccountDao] always
     *   reads/writes id 1).
     * - the `UNIQUE(address, session_id)` on `e2e_sessions` is a unique
     *   INDEX (`index_e2e_sessions_address_session_id`), not a table
     *   constraint — Room's form for a unique `@Index`, same enforcement
     *   (the notes tables do the same for their UUID uniques).
     *
     * Plus one column the §8.1 DDL does not define: `last_bundle_reply_at`
     * (nullable, null = never replied) on `e2e_peers` persists the §2.3
     * bundle-reply rate limit (at most one bundle per sender per day),
     * which the probe policy reads back before answering a probe.
     */
    val MIGRATION_21_22: Migration = object : Migration(21, 22) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `e2e_account` (
                    `id` INTEGER NOT NULL,
                    `pickle` TEXT NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `e2e_peers` (
                    `address` TEXT NOT NULL,
                    `state` TEXT NOT NULL,
                    `their_curve_key` TEXT,
                    `their_ed_key` TEXT,
                    `verified` INTEGER NOT NULL DEFAULT 0,
                    `last_probe_at` INTEGER,
                    `probe_attempts` INTEGER NOT NULL DEFAULT 0,
                    `window_started_at` INTEGER,
                    `last_bundle_reply_at` INTEGER,
                    `updated_at` INTEGER NOT NULL,
                    PRIMARY KEY(`address`)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `e2e_sessions` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `address` TEXT NOT NULL,
                    `session_id` TEXT NOT NULL,
                    `pickle` TEXT NOT NULL,
                    `is_current` INTEGER NOT NULL DEFAULT 0,
                    `created_at` INTEGER NOT NULL,
                    `last_used_at` INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_e2e_sessions_address_session_id` " +
                    "ON `e2e_sessions` (`address`, `session_id`)",
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `e2e_fragments` (
                    `sender` TEXT NOT NULL,
                    `msg_id` TEXT NOT NULL,
                    `idx` INTEGER NOT NULL,
                    `total` INTEGER NOT NULL,
                    `chunk` TEXT NOT NULL,
                    `received_at` INTEGER NOT NULL,
                    PRIMARY KEY(`sender`, `msg_id`, `idx`)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `e2e_notices` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `conversation_id` INTEGER NOT NULL,
                    `kind` TEXT NOT NULL,
                    `date` INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `encrypted` INTEGER NOT NULL DEFAULT 0")
            db.execSQL(
                "ALTER TABLE `messages` ADD COLUMN `decrypt_failed` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `ciphertext` TEXT")
        }
    }

    /**
     * E2E media encryption (round 48) — three columns on `e2e_peers`
     * (`media_capable`, `media_announced`, `handshake_channel`) + one
     * new table (`e2e_media_keys`).
     *
     * Strictly additive: the table is born empty, and existing peer
     * rows project the defaults (not media-capable, declaration not
     * sent, channel unknown). The `CREATE TABLE` statement repeats
     * the form Room generates for the entity (columns, `NOT NULL`,
     * `PRIMARY KEY`): `runMigrationsAndValidate` compares the real
     * table against the exported schema and would refuse the
     * slightest gap.
     *
     * - `media_capable` (0) says the peer declared it handles
     *   encrypted media (the 0x03 capability packet). Old builds
     *   never declare, so media to them stays plain.
     * - `media_announced` (0) says WE already sent our declaration
     *   to this peer; the thread-open hook sends it exactly once.
     * - `handshake_channel` (NULL) is the channel our outbound
     *   handshake packets provably used (`DATA_SMS` / `TEXT_SMS`).
     *   Rows whose handshake predates round 48 keep NULL, and the
     *   declaration then goes out on BOTH channels, once.
     * - `e2e_media_keys` holds received per-file keys waiting for
     *   their MMS part (the key travels as SMS, the ciphertext as
     *   MMS — the two channels deliver independently). The key is
     *   stored base64'd in SQLCipher: the whole database is
     *   encrypted at rest, so no extra pickle wrap is needed.
     */
    val MIGRATION_22_23: Migration = object : Migration(22, 23) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `media_capable` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `media_announced` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL("ALTER TABLE `e2e_peers` ADD COLUMN `handshake_channel` TEXT")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `e2e_media_keys` (
                    `file_id` TEXT NOT NULL,
                    `key_b64` TEXT NOT NULL,
                    `mime` TEXT NOT NULL,
                    `size` INTEGER NOT NULL,
                    `sha256` TEXT NOT NULL,
                    `name` TEXT,
                    `received_at` INTEGER NOT NULL,
                    PRIMARY KEY(`file_id`)
                )
                """.trimIndent(),
            )
        }
    }

    /**
     * E2E encrypted groups (round 49) — two columns on `e2e_peers`
     * (`group_capable`, `group_announced`) + two new tables
     * (`e2e_group_keys`, `e2e_group_distributions`).
     *
     * Strictly additive: the tables are born empty, and existing
     * peer rows project the defaults (not group-capable,
     * declaration not sent — the next announce trigger re-sends
     * the combined 0x03 packet, both bits set). The `CREATE TABLE`
     * statements repeat the form Room generates for the entities
     * (columns, `NOT NULL`, composite `PRIMARY KEY`):
     * `runMigrationsAndValidate` compares the real tables against
     * the exported schema and would refuse the slightest gap.
     *
     * - `group_capable` (0) says the peer declared it handles
     *   encrypted groups (the 0x03 capability packet, flags bit
     *   1). Old builds never declare, so a group with one stays
     *   plain.
     * - `group_announced` (0) says WE already sent our capability
     *   declaration (both bits) to this peer; the thread-open
     *   hook sends it when either announced flag is unset.
     * - `e2e_group_keys` holds the sender keys: ours per group,
     *   and each member's per group (up to 3 generations per
     *   sender — old generations stay for in-flight decrypt).
     *   The key is stored base64'd in SQLCipher: the whole
     *   database is encrypted at rest, so no extra pickle wrap
     *   is needed.
     * - `e2e_group_distributions` records which members already
     *   received our current key for a group (the send-path
     *   ensure skips them) and when (a key request within 24 h
     *   of a send is ignored — the rate limit).
     */
    val MIGRATION_23_24: Migration = object : Migration(23, 24) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `group_capable` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `group_announced` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_notices` ADD COLUMN `subject` TEXT",
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `e2e_group_keys` (
                    `group_id` TEXT NOT NULL,
                    `sender_address` TEXT NOT NULL,
                    `key_id` TEXT NOT NULL,
                    `key_b64` TEXT NOT NULL,
                    `members_csv` TEXT NOT NULL,
                    `key_generation` INTEGER NOT NULL,
                    `sender_curve_key_b64` TEXT,
                    `is_own` INTEGER NOT NULL DEFAULT 0,
                    `is_current` INTEGER NOT NULL DEFAULT 0,
                    `created_at` INTEGER NOT NULL,
                    PRIMARY KEY(`group_id`, `sender_address`, `key_id`)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `e2e_group_distributions` (
                    `group_id` TEXT NOT NULL,
                    `member_address` TEXT NOT NULL,
                    `key_id` TEXT NOT NULL,
                    `distributed_at` INTEGER NOT NULL,
                    PRIMARY KEY(`group_id`, `member_address`, `key_id`)
                )
                """.trimIndent(),
            )
        }
    }

    val MIGRATION_24_25: Migration = object : Migration(24, 25) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `messages` ADD COLUMN `reaction_by_address` TEXT",
            )
            db.execSQL(
                "ALTER TABLE `messages` ADD COLUMN `reaction_is_own` INTEGER NOT NULL DEFAULT 0",
            )
        }
    }

    /**
     * Round 54 — group-media capability (design §13.7): two
     * columns on `e2e_peers` (`group_media_capable`,
     * `group_media_announced`), mirroring the round-49 group
     * columns. Strictly additive: existing peer rows project the
     * defaults (not group-media-capable, declaration not sent —
     * the next announce trigger re-sends the combined 0x03
     * packet, all three bits set).
     */
    val MIGRATION_25_26: Migration = object : Migration(25, 26) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `group_media_capable` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `group_media_announced` INTEGER NOT NULL DEFAULT 0",
            )
        }
    }

    /**
     * Round 58 — gated automatic `RLYH:` fallback (design §2.4):
     * one nullable column on `e2e_peers`
     * (`last_auto_fallback_at`), the epoch ms of the last
     * automatic fallback probe sent to the peer. Strictly
     * additive: existing peer rows project NULL = no fallback
     * ever sent, so the fallback's own cap (one per 24 hours)
     * starts unspent for every peer.
     */
    val MIGRATION_26_27: Migration = object : Migration(26, 27) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `last_auto_fallback_at` INTEGER",
            )
        }
    }

    /**
     * Round 60 — automatic re-probe schedule (design §2.4): two
     * columns on `e2e_peers` (`retry_attempts`,
     * `retry_window_started_at`), the retry allowance's own
     * bookkeeping, deliberately separate from the 30-day probe
     * budget (`probe_attempts` / `window_started_at`). Strictly
     * additive: existing peer rows project the defaults (zero
     * retries spent, no window — the next probe opens a fresh
     * one-hour window, so a pair already stalled when the app
     * updates gets its retries from the next probe or thread-open
     * probe, not from stale state).
     */
    val MIGRATION_27_28: Migration = object : Migration(27, 28) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `retry_attempts` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `retry_window_started_at` INTEGER",
            )
        }
    }

    /**
     * Round 63 — per-message pin in note threads: two nullable
     * columns on `notes` (`pinned_message_id`,
     * `pinned_message_at`), the pinned entry and the pin date,
     * mirroring the conversation pin (v15). Strictly additive:
     * existing note rows project NULL = nothing pinned.
     */
    val MIGRATION_28_29: Migration = object : Migration(28, 29) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `notes` ADD COLUMN `pinned_message_id` INTEGER",
            )
            db.execSQL(
                "ALTER TABLE `notes` ADD COLUMN `pinned_message_at` INTEGER",
            )
        }
    }

    /**
     * Round 64 — two new tables: `custom_categories` (the
     * user-created categories: name, sort order, optional colour) and
     * `conversation_category_cross_ref` (the many-to-many assignment;
     * both foreign keys CASCADE, so deleting a category only
     * unassigns its conversations and deleting a conversation drops
     * its assignments). Strictly additive: both tables are born empty.
     */
    val MIGRATION_29_30: Migration = object : Migration(29, 30) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `custom_categories` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`name` TEXT NOT NULL, " +
                    "`sort_order` INTEGER NOT NULL, " +
                    "`color_argb` INTEGER)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_custom_categories_sort_order` " +
                    "ON `custom_categories` (`sort_order`)",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `conversation_category_cross_ref` (" +
                    "`conversation_id` INTEGER NOT NULL, " +
                    "`custom_category_id` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`conversation_id`, `custom_category_id`), " +
                    "FOREIGN KEY(`conversation_id`) REFERENCES `conversations`(`id`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE, " +
                    "FOREIGN KEY(`custom_category_id`) REFERENCES `custom_categories`(`id`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS " +
                    "`index_conversation_category_cross_ref_custom_category_id` " +
                    "ON `conversation_category_cross_ref` (`custom_category_id`)",
            )
        }
    }

    /**
     * Round 67 — one new table: `conversation_builtin_category_cross_ref`
     * (the explicit assignment of a conversation to built-in filter
     * categories: conversation id + enum name, the foreign key CASCADEs
     * so deleting a conversation drops its rows). Strictly additive:
     * the table is born empty, so every conversation keeps its
     * classifier category until the user assigns it by hand (see
     * [com.relay.sms.data.local.db.entity
     * .ConversationBuiltinCategoryCrossRef]).
     */
    val MIGRATION_30_31: Migration = object : Migration(30, 31) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `conversation_builtin_category_cross_ref` (" +
                    "`conversation_id` INTEGER NOT NULL, " +
                    "`builtin_category` TEXT NOT NULL, " +
                    "PRIMARY KEY(`conversation_id`, `builtin_category`), " +
                    "FOREIGN KEY(`conversation_id`) REFERENCES `conversations`(`id`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS " +
                    "`index_conversation_builtin_category_cross_ref_builtin_category` " +
                    "ON `conversation_builtin_category_cross_ref` (`builtin_category`)",
            )
        }
    }

    /**
     * Round 68 — read receipts (Relay-to-Relay, 1:1): one new
     * nullable column on `messages`, `read_at` — the epoch-millis
     * timestamp of the peer's first read of an outgoing message
     * (see [com.relay.sms.data.local.db.entity.MessageEntity
     * .readAt]). Strictly additive: every existing row keeps
     * `read_at = NULL` (never read), so old threads render
     * exactly as before.
     */
    val MIGRATION_31_32: Migration = object : Migration(31, 32) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `read_at` INTEGER")
        }
    }

    /**
     * Round 69 — encrypted media captions: one new nullable
     * column on `e2e_media_keys`, `caption_b64` — the caption
     * encrypted with the file's own media key (base64 of the
     * AEAD envelope; see [com.relay.sms.e2e.E2eMediaKeyMessage]).
     * The caption arrives inside the key message and must wait
     * for its MMS part (or the thread) exactly like the key
     * itself, so it lives on the key row. Strictly additive:
     * existing rows project NULL = no encrypted caption, and the
     * thread falls back to the plain MMS text part.
     *
     * No `33.json` is hand-written: the checked-in schema JSONs
     * already stop at v26 while the database is at v32 (rounds
     * 60–68 shipped migrations without them), and the Gradle
     * build's Room export regenerates the JSON before the
     * migration test packages it — hand-deriving seven versions
     * of deltas would only risk a wrong TableInfo.
     */
    val MIGRATION_32_33: Migration = object : Migration(32, 33) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `e2e_media_keys` ADD COLUMN `caption_b64` TEXT")
        }
    }

    /**
     * Round 71 — schema v34 holds TWO items' additive columns on
     * `conversations` (one migration, so the 33→34 step stays
     * single — the items landed in the same round):
     *
     * Item 15 — custom background per chat: three new nullable
     * columns — `background_image_path` (TEXT, the `filesDir`-
     * relative image file, or null), `background_color_argb`
     * (INTEGER, the solid-colour background, or null) and
     * `background_brightness` (REAL, 0.0–1.0, or null = the
     * per-theme default dimming). Existing rows keep NULL = the
     * default theme background.
     *
     * Item 14 — the gradient preset id for the outgoing bubbles:
     * one new nullable column, `bubble_gradient_id` — the stable
     * preset id (`olive`, `blue`, `violet`, `teal`), `NULL` = no
     * gradient. Existing rows project NULL = the solid colour (or
     * default) they already had, and no row is touched.
     */
    val MIGRATION_33_34: Migration = object : Migration(33, 34) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `conversations` ADD COLUMN `background_image_path` TEXT")
            db.execSQL("ALTER TABLE `conversations` ADD COLUMN `background_color_argb` INTEGER")
            db.execSQL("ALTER TABLE `conversations` ADD COLUMN `background_brightness` REAL")
            db.execSQL("ALTER TABLE `conversations` ADD COLUMN `bubble_gradient_id` TEXT")
        }
    }

    /**
     * Round 71 item 18 — one nullable column: `note_messages.reply_to_message_id` (the local
     * id of the entry in the same note this one replies to, NULL = not a reply — the SMS
     * `messages.reply_to_message_id` pattern). Strictly additive: existing rows keep NULL
     * (no entry quoted anything before this version).
     */
    val MIGRATION_34_35: Migration = object : Migration(34, 35) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `note_messages` ADD COLUMN `reply_to_message_id` INTEGER")
        }
    }

    /**
     * Gap 3 — one nullable column: `e2e_peers.safety_number` (TEXT,
     * the peer's FORMATTED safety number as sent by the hub — 12
     * groups of 5 digits — or NULL while the peer holds no keys
     * yet). Strictly additive: existing rows keep NULL (no number
     * was ever stored on the tablet before this version), and the
     * hub phone never writes this column — it derives the number
     * from its keys and only sends the formatted string.
     */
    val MIGRATION_35_36: Migration = object : Migration(35, 36) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `e2e_peers` ADD COLUMN `safety_number` TEXT")
        }
    }

    /**
     * Item 7 (incoming replies as quotes) — two nullable columns
     * on `messages`, `reply_quote_sender` (TEXT, the quoted
     * message's sender address) and `reply_quote_text` (TEXT,
     * its first ~140 characters): the quote snapshot as carried
     * on the wire (plain-SMS visible block, or encrypted reply
     * envelope). Strictly additive: existing rows keep NULL =
     * not a reply, and the thread renders from
     * `reply_to_message_id` exactly as before.
     */
    val MIGRATION_36_37: Migration = object : Migration(36, 37) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `reply_quote_sender` TEXT")
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `reply_quote_text` TEXT")
        }
    }

    /**
     * Round A (custom sticker packs) — two tables neuves:
     * `sticker_packs` (id TEXT PK, title TEXT NOT NULL, author TEXT
     * nullable, cover_file TEXT NOT NULL, source TEXT NOT NULL,
     * created_at INTEGER NOT NULL, sticker_count INTEGER NOT NULL)
     * and `sticker_pack_items` (pack_id TEXT + file TEXT composite
     * PK, emoji TEXT NOT NULL, sort_order INTEGER NOT NULL, FK to
     * `sticker_packs(id)` CASCADE, index on (pack_id, sort_order)).
     * Strictly additive: both tables are born empty.
     */
    val MIGRATION_37_38: Migration = object : Migration(37, 38) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `sticker_packs` (" +
                    "`id` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                    "`author` TEXT, `cover_file` TEXT NOT NULL, " +
                    "`source` TEXT NOT NULL, `created_at` INTEGER NOT NULL, " +
                    "`sticker_count` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `sticker_pack_items` (" +
                    "`pack_id` TEXT NOT NULL, `file` TEXT NOT NULL, " +
                    "`emoji` TEXT NOT NULL, `sort_order` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`pack_id`, `file`), " +
                    "FOREIGN KEY(`pack_id`) REFERENCES `sticker_packs`(`id`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_sticker_pack_items_pack_id_sort_order` " +
                    "ON `sticker_pack_items` (`pack_id`, `sort_order`)",
            )
        }
    }

    /**
     * Note category/Vault — three columns on `notes`: `in_vault`
     * (INTEGER NOT NULL DEFAULT 0), `category` (TEXT, the built-in
     * category name) and `custom_category_id` (INTEGER), plus the
     * `in_vault` index. Strictly additive: existing rows project
     * not-in-vault / no category (Personal, as before).
     */
    val MIGRATION_38_39: Migration = object : Migration(38, 39) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `notes` ADD COLUMN `in_vault` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL("ALTER TABLE `notes` ADD COLUMN `category` TEXT")
            db.execSQL("ALTER TABLE `notes` ADD COLUMN `custom_category_id` INTEGER")
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_notes_in_vault` ON `notes` (`in_vault`)",
            )
        }
    }

    /**
     * Chunk recovery — two columns on `e2e_peers`
     * (`chunk_recovery_capable`, `chunk_recovery_announced`),
     * mirroring the round-54 group-media columns. Strictly
     * additive: existing peer rows project the defaults (not
     * chunk-recovery-capable, declaration not sent — the next
     * announce trigger re-sends the combined 0x03 packet, all
     * four bits set).
     */
    val MIGRATION_39_40: Migration = object : Migration(39, 40) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `chunk_recovery_capable` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `chunk_recovery_announced` INTEGER NOT NULL DEFAULT 0",
            )
        }
    }

    /**
     * Edit/delete — three columns on `messages`
     * (`e2e_message_id` TEXT nullable + its index, `edited_at`
     * INTEGER nullable, `edit_revision` INTEGER NOT NULL
     * DEFAULT 0), two columns on `e2e_peers`
     * (`edit_delete_capable`, `edit_delete_announced`, mirroring
     * the chunk-recovery columns), and the
     * `e2e_message_mutations` pending/tombstone table (composite
     * PK on scope + sender + message id, plus the message-id
     * index). Strictly additive: existing rows project NULL / 0
     * (no identified messages, no peer declared edit/delete yet —
     * the next announce trigger re-sends the combined 0x03
     * packet, all five bits set) and the table is born empty.
     */
    val MIGRATION_40_41: Migration = object : Migration(40, 41) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `e2e_message_id` TEXT")
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `edited_at` INTEGER")
            db.execSQL(
                "ALTER TABLE `messages` ADD COLUMN `edit_revision` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_messages_e2e_message_id` " +
                    "ON `messages` (`e2e_message_id`)",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `edit_delete_capable` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `edit_delete_announced` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `e2e_message_mutations` (" +
                    "`scope_key` TEXT NOT NULL, `sender_address` TEXT NOT NULL, " +
                    "`e2e_message_id` TEXT NOT NULL, `kind` TEXT NOT NULL, " +
                    "`revision` INTEGER NOT NULL, `mutated_at` INTEGER NOT NULL, " +
                    "`body` TEXT, `updated_at` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`scope_key`, `sender_address`, `e2e_message_id`))",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_e2e_message_mutations_e2e_message_id` " +
                    "ON `e2e_message_mutations` (`e2e_message_id`)",
            )
        }
    }

    /**
     * Media delete-for-everyone — two columns on `e2e_peers`
     * (`media_delete_capable`, `media_delete_announced`, flags
     * bit 5) and `e2e_message_id` on `e2e_media_keys` (the
     * stable UUID a media key message may carry). Strictly
     * additive: existing rows project 0 / NULL (no peer declared
     * bit 5, no identified media — the next announce re-sends
     * the combined packet with all six bits).
     */
    val MIGRATION_41_42: Migration = object : Migration(41, 42) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `media_delete_capable` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `media_delete_announced` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL("ALTER TABLE `e2e_media_keys` ADD COLUMN `e2e_message_id` TEXT")
        }
    }

    /**
     * Details Email/Share on linked devices — synced contact
     * email addresses in the client cache. Additive: existing
     * rows read as no email until the next contacts snapshot.
     */
    val MIGRATION_42_43: Migration = object : Migration(42, 43) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `synced_contacts` ADD COLUMN `emails` TEXT")
        }
    }

    /**
     * Avatar MMS: two columns on `e2e_peers`
     * (`avatar_mms_capable`, `avatar_mms_announced`, flags
     * bit 6). Strictly additive: existing rows project 0 (no
     * peer declared bit 6; avatar chunks by SMS until the
     * next declaration round).
     */
    val MIGRATION_43_44: Migration = object : Migration(43, 44) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `avatar_mms_capable` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `avatar_mms_announced` INTEGER NOT NULL DEFAULT 0",
            )
        }
    }

    /** Group Leave (E2E + plain): conversation markers, peer bit 7, tombstone table. */
    val MIGRATION_44_45: Migration = object : Migration(44, 45) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `conversations` ADD COLUMN `group_left_at` INTEGER")
            db.execSQL("ALTER TABLE `conversations` ADD COLUMN `group_blocked_at` INTEGER")
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `group_leave_capable` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `group_leave_announced` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `e2e_group_leaves` (" +
                    "`group_id` TEXT NOT NULL, `leaver_address` TEXT NOT NULL, " +
                    "`members_csv` TEXT NOT NULL, `left_at` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`group_id`))",
            )
        }
    }

    /** Group rejoin capability (flags2 bit 0) on e2e_peers. */
    val MIGRATION_45_46: Migration = object : Migration(45, 46) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `group_rejoin_capable` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `group_rejoin_announced` INTEGER NOT NULL DEFAULT 0",
            )
        }
    }

    /** Transfer-key envelope: peer flags2 bit 1 + media-key transfer columns. */
    val MIGRATION_46_47: Migration = object : Migration(46, 47) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `transfer_key_capable` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `transfer_key_announced` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL("ALTER TABLE `e2e_media_keys` ADD COLUMN `thumb_b64` TEXT")
            db.execSQL("ALTER TABLE `e2e_media_keys` ADD COLUMN `transfer_id` TEXT")
            db.execSQL("ALTER TABLE `e2e_media_keys` ADD COLUMN `chunk_index` INTEGER")
            db.execSQL("ALTER TABLE `e2e_media_keys` ADD COLUMN `chunk_total` INTEGER")
            db.execSQL("ALTER TABLE `e2e_media_keys` ADD COLUMN `transfer_master_b64` TEXT")
        }
    }

    /** Relay Pro: filter-rule table + scheduled recurrence column. */
    val MIGRATION_47_48: Migration = object : Migration(47, 48) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `custom_filter_rules` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`match_type` TEXT NOT NULL, `match_value` TEXT NOT NULL, " +
                    "`target_builtin` TEXT, `target_custom_id` INTEGER, " +
                    "`enabled` INTEGER NOT NULL, `sort_order` INTEGER NOT NULL)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_custom_filter_rules_sort_order` " +
                    "ON `custom_filter_rules` (`sort_order`)",
            )
            db.execSQL("ALTER TABLE `scheduled_messages` ADD COLUMN `recurrence` TEXT")
        }
    }

    /** Relay Pro: the optional filter-rule name (desktop-authored rules). */
    val MIGRATION_48_49: Migration = object : Migration(48, 49) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `custom_filter_rules` ADD COLUMN `name` TEXT")
        }
    }

    /**
     * Relay Official: the built-in announcement conversation's three
     * tables (visible built-in announcements, deleted-id tombstones,
     * and the singleton mute/block/category state). Strictly
     * additive, born empty — the 1.0.0 announcement is seeded from
     * the built-in catalog on the first main-list open; nothing is
     * ever fetched.
     */
    val MIGRATION_49_50: Migration = object : Migration(49, 50) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `relay_announcements` (" +
                    "`id` TEXT NOT NULL, `title` TEXT NOT NULL, `body` TEXT NOT NULL, " +
                    "`published_at` INTEGER NOT NULL, " +
                    "`read` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`))",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_relay_announcements_published_at` " +
                    "ON `relay_announcements` (`published_at`)",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `relay_announcement_tombstones` (" +
                    "`id` TEXT NOT NULL, `deleted_at` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `relay_announcement_state` (" +
                    "`id` INTEGER NOT NULL, " +
                    "`muted` INTEGER NOT NULL DEFAULT 0, " +
                    "`blocked` INTEGER NOT NULL DEFAULT 0, " +
                    "`category` TEXT, `custom_category_id` INTEGER, " +
                    "PRIMARY KEY(`id`))",
            )
        }
    }

    /** All migrations registered in [DatabaseFactory]. Append new ones here in version order. */

    /** Compact v3 media key capability (flags2 bit 2) on e2e_peers. */
    val MIGRATION_50_51: Migration = object : Migration(50, 51) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `compact_media_key_capable` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `compact_media_key_announced` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
        }
    }

    /** Binary v4 media key capability (flags2 bit 3) on e2e_peers. */
    val MIGRATION_51_52: Migration = object : Migration(51, 52) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `binary_media_key_capable` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `binary_media_key_announced` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
        }
    }

    /** Slim v7 transfer envelope capability (flags2 bit 5) on e2e_peers. */
    val MIGRATION_52_53: Migration = object : Migration(52, 53) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `slim_transfer_capable` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `slim_transfer_announced` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
        }
    }

    /**
     * Slim v8 (flags2 bit 6) supersedes v7 (bit 5): the v7
     * envelope still cost 2 SMS segments (Olm CBC padding),
     * so stored v7 capable/announced flags must not be read
     * as v8 — reset both so the next thread open re-declares
     * and the peer's bit-6 declaration is recorded fresh.
     */
    val MIGRATION_53_54: Migration = object : Migration(53, 54) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "UPDATE `e2e_peers` SET `slim_transfer_capable` = 0, " +
                    "`slim_transfer_announced` = 0",
            )
        }
    }

    /**
     * The disappearing-messages stamp triggers (schema v55) —
     * the ONE place a message row acquires its timer snapshot,
     * so every inserter (live receive, outgoing mirror, bulk
     * import, client-mode sync, backup restore, the E2E paths)
     * is covered without each seam remembering to stamp.
     *
     * Insert: a visible (`hidden = 0`), readable
     * (`decrypt_failed = 0`) row dated at or after its
     * conversation's `disappearing_changed_at` snapshots the
     * conversation's `disappearing_timer_ms`. Outgoing rows
     * (`direction = 1`) and already-read incoming rows expire at
     * `date + timer`; an unread incoming row keeps
     * `expires_at = NULL` until it is first marked read
     * (`MessageDao.markConversationRead` stamps
     * `read moment + snapshot`). A row inserted WITH a snapshot
     * (an explicit stamp from a sync path) keeps it — the trigger
     * only fills a missing `expires_at` from that snapshot under
     * the same rule, and never overwrites either column.
     * Rows dated before the last timer change — history, bulk
     * imports of old mail — are never stamped.
     *
     * Update: a placeholder that becomes readable
     * (`decrypt_failed` 1 → 0, or `hidden` 1 → 0) is stamped at
     * that moment under the same rule, except a read incoming
     * row expires from NOW, not from its (old) date: it was
     * marked read while unreadable, and expiring it from its
     * date could delete it before the user ever sees the
     * decrypted text.
     *
     * Installed by [MIGRATION_54_55] on upgrade, by the
     * `DatabaseFactory` callback on fresh installs (Room creates
     * tables from the entities, which know nothing of triggers),
     * and re-asserted by
     * `ConversationRepositoryImpl.setDisappearingTimer` — all
     * `IF NOT EXISTS`, so re-running is a no-op. Room's schema
     * validation compares tables, not triggers, so their
     * presence never reads as a migration mismatch.
     */
    val DISAPPEARING_STAMP_TRIGGERS: List<String> = listOf(
        """
        CREATE TRIGGER IF NOT EXISTS relay_disappearing_stamp_insert
        AFTER INSERT ON messages
        WHEN (NEW.disappearing_timer_ms IS NULL OR NEW.expires_at IS NULL)
         AND NEW.hidden = 0
         AND NEW.decrypt_failed = 0
        BEGIN
            UPDATE messages
               SET disappearing_timer_ms = COALESCE(NEW.disappearing_timer_ms, (
                       SELECT c.disappearing_timer_ms FROM conversations c
                        WHERE c.id = NEW.conversation_id
                          AND c.disappearing_timer_ms IS NOT NULL
                          AND c.disappearing_changed_at IS NOT NULL
                          AND NEW.date >= c.disappearing_changed_at
                   )),
                   expires_at = CASE
                       WHEN NEW.expires_at IS NOT NULL THEN NEW.expires_at
                       WHEN NEW.direction = 1 OR NEW.read = 1 THEN NEW.date + COALESCE(
                           NEW.disappearing_timer_ms,
                           (
                               SELECT c.disappearing_timer_ms FROM conversations c
                                WHERE c.id = NEW.conversation_id
                                  AND c.disappearing_timer_ms IS NOT NULL
                                  AND c.disappearing_changed_at IS NOT NULL
                                  AND NEW.date >= c.disappearing_changed_at
                           )
                       )
                       ELSE NULL
                   END
             WHERE id = NEW.id
               AND (
                   NEW.disappearing_timer_ms IS NOT NULL
                   OR EXISTS (
                       SELECT 1 FROM conversations c
                        WHERE c.id = NEW.conversation_id
                          AND c.disappearing_timer_ms IS NOT NULL
                          AND c.disappearing_changed_at IS NOT NULL
                          AND NEW.date >= c.disappearing_changed_at
                   )
               );
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS relay_disappearing_stamp_update
        AFTER UPDATE OF decrypt_failed, hidden ON messages
        WHEN NEW.disappearing_timer_ms IS NULL
         AND NEW.hidden = 0
         AND NEW.decrypt_failed = 0
         AND (OLD.decrypt_failed = 1 OR OLD.hidden = 1)
        BEGIN
            UPDATE messages
               SET disappearing_timer_ms = (
                       SELECT c.disappearing_timer_ms FROM conversations c
                        WHERE c.id = NEW.conversation_id
                          AND c.disappearing_timer_ms IS NOT NULL
                          AND c.disappearing_changed_at IS NOT NULL
                          AND NEW.date >= c.disappearing_changed_at
                   ),
                   expires_at = CASE
                       WHEN NEW.direction = 1 THEN NEW.date + (
                           SELECT c.disappearing_timer_ms FROM conversations c
                            WHERE c.id = NEW.conversation_id
                              AND c.disappearing_timer_ms IS NOT NULL
                              AND c.disappearing_changed_at IS NOT NULL
                              AND NEW.date >= c.disappearing_changed_at
                       )
                       WHEN NEW.read = 1 THEN
                           CAST(strftime('%s', 'now') AS INTEGER) * 1000 + (
                           SELECT c.disappearing_timer_ms FROM conversations c
                            WHERE c.id = NEW.conversation_id
                              AND c.disappearing_timer_ms IS NOT NULL
                              AND c.disappearing_changed_at IS NOT NULL
                              AND NEW.date >= c.disappearing_changed_at
                       )
                       ELSE NULL
                   END
             WHERE id = NEW.id
               AND EXISTS (
                       SELECT 1 FROM conversations c
                        WHERE c.id = NEW.conversation_id
                          AND c.disappearing_timer_ms IS NOT NULL
                          AND c.disappearing_changed_at IS NOT NULL
                          AND NEW.date >= c.disappearing_changed_at
                   );
        END
        """.trimIndent(),
    )

    /**
     * v54 → v55 (disappearing messages) — strictly additive:
     *
     *  - `conversations.disappearing_timer_ms` +
     *    `disappearing_changed_at` (both nullable INTEGER): the
     *    conversation's current timer and when it last changed.
     *    NULL = off / never changed.
     *  - `messages.disappearing_timer_ms` (the per-message
     *    snapshot) + `expires_at` (both nullable INTEGER) and
     *    the `index_messages_expires_at` index the purge sweep
     *    and next-expiry lookup filter on.
     *  - `e2e_peers.disappearing_capable` +
     *    `disappearing_announced` (`INTEGER NOT NULL DEFAULT 0`,
     *    the next capability-flag pair).
     *  - The stamp triggers ([DISAPPEARING_STAMP_TRIGGERS]).
     *
     * No existing row is stamped: every timer starts off, so
     * nothing already stored can expire.
     */
    val MIGRATION_54_55: Migration = object : Migration(54, 55) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `conversations` ADD COLUMN `disappearing_timer_ms` INTEGER",
            )
            db.execSQL(
                "ALTER TABLE `conversations` ADD COLUMN `disappearing_changed_at` INTEGER",
            )
            db.execSQL(
                "ALTER TABLE `messages` ADD COLUMN `disappearing_timer_ms` INTEGER",
            )
            db.execSQL(
                "ALTER TABLE `messages` ADD COLUMN `expires_at` INTEGER",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_messages_expires_at` " +
                    "ON `messages` (`expires_at`)",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `disappearing_capable` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `disappearing_announced` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
            for (trigger in DISAPPEARING_STAMP_TRIGGERS) db.execSQL(trigger)
        }
    }

    /**
     * v55 -> v56 (WebRTC extras capability) — strictly additive:
     * `e2e_peers.webrtc_extras_capable` + `webrtc_extras_announced`
     * (`INTEGER NOT NULL DEFAULT 0`, the flags3 bit 0 pair).
     * Existing rows project 0 / 0: the peer has not declared
     * WebRTC extras and our declaration carrying flags3 has not
     * gone out yet, so the next announce trigger re-declares.
     */
    val MIGRATION_55_56: Migration = object : Migration(55, 56) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `webrtc_extras_capable` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `webrtc_extras_announced` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
        }
    }

    /**
     * v56 -> v57 (direct text capability) — strictly additive:
     * `e2e_peers.direct_text_capable` + `direct_text_announced`
     * (`INTEGER NOT NULL DEFAULT 0`, the flags3 bit 1 pair).
     * Existing rows project 0 / 0: the peer has not declared
     * direct text and our declaration carrying flags3 bit 1
     * has not gone out yet, so the next announce trigger
     * re-declares (and the bounded re-declare proxy now keys
     * on this newest bit).
     */
    val MIGRATION_56_57: Migration = object : Migration(56, 57) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `direct_text_capable` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `direct_text_announced` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
        }
    }

    /**
     * v57 -> v58 (direct media capability) — strictly additive:
     * `e2e_peers.direct_media_capable` + `direct_media_announced`
     * (`INTEGER NOT NULL DEFAULT 0`, the flags3 bit 2 pair).
     * Existing rows project 0 / 0: the peer has not declared
     * direct media and our declaration carrying flags3 bit 2
     * has not gone out yet, so the next announce trigger
     * re-declares (and the bounded re-declare proxy now keys
     * on this newest bit).
     */
    val MIGRATION_57_58: Migration = object : Migration(57, 58) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `direct_media_capable` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `direct_media_announced` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
        }
    }

    /**
     * v58 -> v59 (direct bolt) — strictly additive:
     * `messages.via_direct` (`INTEGER NOT NULL DEFAULT 0`).
     * Existing rows project 0: no bolt for history whose
     * transport was never recorded.
     */
    val MIGRATION_58_59: Migration = object : Migration(58, 59) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `messages` ADD COLUMN `via_direct` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
        }
    }

    /**
     * v59 -> v60 (direct media stream v2 capability) — strictly
     * additive: `e2e_peers.direct_media_stream_v2_capable` +
     * `direct_media_stream_v2_announced`
     * (`INTEGER NOT NULL DEFAULT 0`, the flags3 bit 3 pair).
     * Existing rows project 0 / 0: the peer has not declared
     * direct media stream v2 and our declaration carrying
     * flags3 bit 3 has not gone out yet, so the next announce
     * trigger re-declares (and the bounded re-declare proxy
     * now keys on this newest bit).
     */
    val MIGRATION_59_60: Migration = object : Migration(59, 60) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `direct_media_stream_v2_capable` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `e2e_peers` ADD COLUMN `direct_media_stream_v2_announced` " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
        }
    }

    /**
     * v60 -> v61 (MMS download retry) — strictly additive: the new
     * `pending_mms_downloads` table, born empty. An incoming MMS is
     * persisted here before its first download attempt so a failed
     * download can be retried until the carrier expiry instead of
     * being lost with its WAP-push notification.
     */
    val MIGRATION_60_61: Migration = object : Migration(60, 61) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `pending_mms_downloads` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`dedupe_key` TEXT NOT NULL, " +
                    "`content_location` TEXT NOT NULL, " +
                    "`transaction_id` TEXT, " +
                    "`sender` TEXT, " +
                    "`sub_id` INTEGER, " +
                    "`expiry_at` INTEGER NOT NULL, " +
                    "`attempts` INTEGER NOT NULL DEFAULT 0, " +
                    "`state` TEXT NOT NULL, " +
                    "`created_at` INTEGER NOT NULL, " +
                    "`updated_at` INTEGER NOT NULL)",
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS " +
                    "`index_pending_mms_downloads_dedupe_key` " +
                    "ON `pending_mms_downloads` (`dedupe_key`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_pending_mms_downloads_expiry_at` " +
                    "ON `pending_mms_downloads` (`expiry_at`)",
            )
        }
    }

    val ALL: Array<Migration> = arrayOf(
        MIGRATION_1_2,
        MIGRATION_2_3,
        MIGRATION_3_4,
        MIGRATION_4_5,
        MIGRATION_5_6,
        MIGRATION_6_7,
        MIGRATION_7_8,
        MIGRATION_8_9,
        MIGRATION_9_10,
        MIGRATION_10_11,
        MIGRATION_11_12,
        MIGRATION_12_13,
        MIGRATION_13_14,
        MIGRATION_14_15,
        MIGRATION_15_16,
        MIGRATION_16_17,
        MIGRATION_17_18,
        MIGRATION_18_19,
        MIGRATION_19_20,
        MIGRATION_20_21,
        MIGRATION_21_22,
        MIGRATION_22_23,
        MIGRATION_23_24,
        MIGRATION_24_25,
        MIGRATION_25_26,
        MIGRATION_26_27,
        MIGRATION_27_28,
        MIGRATION_28_29,
        MIGRATION_29_30,
        MIGRATION_30_31,
        MIGRATION_31_32,
        MIGRATION_32_33,
        MIGRATION_33_34,
        MIGRATION_34_35,
        MIGRATION_35_36,
        MIGRATION_36_37,
        MIGRATION_37_38,
        MIGRATION_38_39,
        MIGRATION_39_40,
        MIGRATION_40_41,
        MIGRATION_41_42,
        MIGRATION_42_43,
        MIGRATION_43_44,
        MIGRATION_44_45,
        MIGRATION_45_46,
        MIGRATION_46_47,
        MIGRATION_47_48,
        MIGRATION_48_49,
        MIGRATION_49_50,
        MIGRATION_50_51,
        MIGRATION_51_52,
        MIGRATION_52_53,
        MIGRATION_53_54,
        MIGRATION_54_55,
        MIGRATION_55_56,
        MIGRATION_56_57,
        MIGRATION_57_58,
        MIGRATION_58_59,
        MIGRATION_59_60,
        MIGRATION_60_61,
    )
}
