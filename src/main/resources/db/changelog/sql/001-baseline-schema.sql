-- Baseline schema for Nibras, generated from the JPA entity model (Hibernate 7, PostgreSQL).
-- Applied only to empty databases; existing databases are marked as already at baseline.

    create table account_deletion_requests (
        purge_after timestamp(6) not null,
        requested_at timestamp(6) not null,
        resolved_at timestamp(6),
        id uuid not null,
        user_id uuid not null,
        status varchar(24) not null check ((status in ('PENDING_DELETION','CANCELLED','ANONYMIZED','PURGED'))),
        primary key (id)
    );

    create table admin_breakglass_cases (
        approved_at timestamp(6),
        closed_at timestamp(6),
        expires_at timestamp(6),
        opened_at timestamp(6) not null,
        approved_by uuid,
        id uuid not null,
        opened_by uuid not null,
        target_user_id uuid not null,
        status varchar(20) not null check ((status in ('PENDING_APPROVAL','OPEN','CLOSED','REJECTED'))),
        kind varchar(30) not null check ((kind in ('LEGAL_HOLD','LAW_ENFORCEMENT','SAFETY_INVESTIGATION'))),
        case_ref varchar(120),
        reason varchar(1000) not null,
        primary key (id)
    );

    create table admin_saved_log_views (
        created_at timestamp(6) not null,
        admin_id uuid not null,
        id uuid not null,
        name varchar(80) not null,
        query text not null,
        primary key (id)
    );

    create table analytics_alert_config (
        enabled boolean not null,
        z_alert float(53) not null,
        z_warn float(53) not null,
        min_volume bigint not null,
        metric varchar(80) not null,
        primary key (metric)
    );

    create table answer_attachments (
        display_order integer not null,
        duration_seconds integer,
        created_at timestamp(6) not null,
        file_size bigint not null,
        updated_at timestamp(6) not null,
        answer_id uuid not null,
        created_by uuid,
        id uuid not null,
        media_asset_id uuid,
        updated_by uuid,
        media_type varchar(20) not null check ((media_type in ('IMAGE','VIDEO','AUDIO','DOCUMENT','SPREADSHEET','DATASET','CODE','ARCHIVE','OTHER'))),
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        mime_type varchar(100) not null,
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        caption varchar(500),
        original_file_name varchar(500) not null,
        file_url TEXT not null,
        s3_key TEXT not null,
        thumbnail_s3_key TEXT,
        thumbnail_url TEXT,
        primary key (id)
    );

    create table answer_reactions (
        created_at timestamp(6),
        answer_id uuid not null,
        user_id uuid not null,
        reaction_type varchar(20) not null check ((reaction_type in ('LIKE'))),
        primary key (answer_id, user_id)
    );

    create table answer_sources (
        display_order integer not null,
        created_at timestamp(6) not null,
        file_size bigint,
        updated_at timestamp(6) not null,
        answer_id uuid not null,
        created_by uuid,
        id uuid not null,
        updated_by uuid,
        isbn varchar(20),
        source_type varchar(20) not null check ((source_type in ('URL','ISBN','MEDIA_FILE','MANUAL'))),
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        mime_type varchar(100),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        original_file_name varchar(500),
        title varchar(500) not null,
        citation_text TEXT,
        file_url TEXT,
        s3_key TEXT,
        url TEXT,
        primary key (id)
    );

    create table chat_user_settings (
        last_seen_visible boolean not null,
        read_receipts_enabled boolean not null,
        typing_indicators_enabled boolean not null,
        created_at timestamp(6) not null,
        updated_at timestamp(6) not null,
        created_by uuid,
        updated_by uuid,
        user_id uuid not null,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        primary key (user_id)
    );

    create table close_friends (
        created_at timestamp(6),
        friend_id uuid not null,
        owner_id uuid not null,
        constraint uq_cf_owner_friend primary key (owner_id, friend_id)
    );

    create table cohort_retention_weekly (
        week_offset integer not null,
        active_count bigint not null,
        cohort_size bigint not null,
        computed_at timestamp(6) not null,
        cohort_week varchar(10) not null,
        id uuid not null,
        primary key (id),
        constraint uq_cohort_cell unique (cohort_week, week_offset)
    );

    create table consent_events (
        granted boolean not null,
        occurred_at timestamp(6) not null,
        id uuid not null,
        user_id uuid not null,
        app_version varchar(40),
        scope varchar(60) not null,
        primary key (id)
    );

    create table conversation_drafts (
        created_at timestamp(6) not null,
        reply_to_id bigint,
        updated_at timestamp(6) not null,
        conversation_id uuid not null,
        created_by uuid,
        id uuid not null,
        updated_by uuid,
        user_id uuid not null,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        body TEXT,
        media jsonb,
        primary key (id),
        constraint uk_draft_member unique (user_id, conversation_id)
    );

    create table conversation_invites (
        max_uses integer,
        revoked boolean not null,
        use_count integer not null,
        created_at timestamp(6) not null,
        expires_at timestamp(6),
        updated_at timestamp(6) not null,
        conversation_id uuid not null,
        created_by uuid,
        created_by_user uuid not null,
        id uuid not null,
        updated_by uuid,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        token_hash varchar(64) not null,
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        primary key (id),
        constraint uk_invite_token_hash unique (token_hash)
    );

    create table conversation_members (
        archived boolean not null,
        marked_unread boolean not null default false not null,
        pinned boolean not null,
        unread_count integer not null,
        cleared_before_message_id bigint not null default 0 not null,
        created_at timestamp(6) not null,
        deleted_at timestamp(6),
        joined_at timestamp(6) not null,
        last_delivered_message_id bigint not null default 0 not null,
        last_read_message_id bigint not null,
        muted_until timestamp(6),
        role varchar(8) not null check ((role in ('OWNER','ADMIN','MEMBER'))),
        updated_at timestamp(6) not null,
        status varchar(10) not null check ((status in ('ACTIVE','RESTRICTED','LEFT','REMOVED'))),
        conversation_id uuid not null,
        created_by uuid,
        updated_by uuid,
        user_id uuid not null,
        join_source varchar(20),
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        primary key (conversation_id, user_id)
    );

    create table conversation_pins (
        created_at timestamp(6) not null,
        message_id bigint not null,
        pinned_at timestamp(6) not null,
        updated_at timestamp(6) not null,
        conversation_id uuid not null,
        created_by uuid,
        id uuid not null,
        pinned_by uuid not null,
        updated_by uuid,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        primary key (id),
        constraint uk_pin_conversation_message unique (conversation_id, message_id)
    );

    create table conversations (
        disappearing_seconds integer not null default 0 not null,
        member_count integer not null,
        created_at timestamp(6) not null,
        deleted_at timestamp(6),
        last_message_at timestamp(6),
        last_message_id bigint,
        type varchar(8) not null check ((type in ('DIRECT','GROUP'))),
        updated_at timestamp(6) not null,
        created_by uuid,
        id uuid not null,
        owner_id uuid not null,
        updated_by uuid,
        moderation_status varchar(20),
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        direct_key varchar(73),
        title varchar(120),
        last_message_preview varchar(160),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        description varchar(500),
        avatar_key varchar(255),
        group_settings jsonb,
        primary key (id),
        constraint uk_conversation_direct_key unique (direct_key)
    );

    create table dead_letters (
        received_at timestamp(6) not null,
        resolved_at timestamp(6),
        status varchar(12) not null check ((status in ('PARKED','REQUEUED','DISCARDED'))),
        id uuid not null,
        resolved_by uuid,
        original_exchange varchar(120),
        original_queue varchar(120),
        routing_key varchar(160),
        type_id varchar(200),
        headers_json text,
        payload_b64 text,
        primary key (id)
    );

    create table deleted_accounts (
        deleted_at timestamp(6) not null,
        id uuid not null,
        primary key (id)
    );

    create table email_send_log (
        created_at timestamp(6) not null,
        id uuid not null,
        outcome varchar(16) not null check ((outcome in ('QUEUED','THROTTLED','DISABLED','MUTED','NO_ADDRESS','SKIPPED','FAILED'))),
        recipient_id uuid,
        kind varchar(40),
        group_key varchar(160),
        error varchar(500),
        primary key (id)
    );

    create table export_jobs (
        created_at timestamp(6) not null,
        expires_at timestamp(6),
        ready_at timestamp(6),
        size_bytes bigint,
        id uuid not null,
        status varchar(16) not null check ((status in ('PENDING','RUNNING','READY','FAILED','EXPIRED'))),
        user_id uuid not null,
        error_message varchar(500),
        file_path varchar(500),
        primary key (id)
    );

    create table feed_ranking_config (
        boost_mutual float(53),
        boost_self float(53),
        damp_explore float(53),
        enabled boolean not null,
        explore_bonus float(53),
        half_life_post float(53),
        half_life_question float(53),
        half_life_reel float(53),
        half_life_research float(53),
        max_author_run integer,
        rollout_percent integer not null,
        seen_damp float(53),
        w_affinity float(53),
        w_comment float(53),
        w_like float(53),
        w_save float(53),
        w_share float(53),
        w_view float(53),
        updated_at timestamp(6),
        id varchar(16) not null,
        updated_by uuid,
        primary key (id)
    );

    create table hidden_keywords (
        created_at timestamp(6) not null,
        id uuid not null,
        user_id uuid not null,
        keyword_display varchar(100) not null,
        keyword_normalized varchar(100) not null,
        primary key (id),
        constraint uq_hidden_keyword_user unique (user_id, keyword_normalized)
    );

    create table hidden_messages (
        hidden_at timestamp(6) not null,
        message_id bigint not null,
        conversation_id uuid not null,
        user_id uuid not null,
        primary key (message_id, user_id)
    );

    create table job_runs (
        items_failed integer,
        items_processed integer,
        duration_ms bigint,
        finished_at timestamp(6),
        started_at timestamp(6) not null,
        id uuid not null,
        outcome varchar(16) not null check ((outcome in ('RUNNING','SUCCESS','FAILED','PARTIAL','SKIPPED'))),
        triggered_by uuid,
        job_name varchar(60) not null,
        host varchar(120),
        error varchar(1000),
        primary key (id)
    );

    create table legal_holds (
        message_count integer,
        approved_at timestamp(6),
        executed_at timestamp(6),
        opened_at timestamp(6) not null,
        status varchar(12) not null check ((status in ('OPEN','APPROVED','EXECUTED','REJECTED'))),
        approved_by uuid,
        conversation_id uuid not null,
        executed_by uuid,
        id uuid not null,
        opened_by uuid not null,
        decision_note varchar(500),
        reason varchar(500) not null,
        primary key (id)
    );

    create table log_alert_firings (
        fired_at timestamp(6) not null,
        severity varchar(10) not null,
        id uuid not null,
        rule_id uuid,
        rule_kind varchar(40) not null,
        dedup_key varchar(160),
        detail varchar(500) not null,
        primary key (id)
    );

    create table log_alert_rules (
        enabled boolean not null,
        window_minutes integer not null,
        created_at timestamp(6) not null,
        threshold bigint not null,
        severity varchar(10) not null check ((severity in ('INFO','MEDIUM','HIGH'))),
        created_by uuid,
        id uuid not null,
        kind varchar(40) not null check ((kind in ('FAILED_LOGIN_PER_ACCOUNT','FAILED_LOGIN_PER_IP','REPORT_PILE_ON','DLQ_ARRIVALS','OTP_ABUSE','PURGE_JOB_SILENCE'))),
        name varchar(120) not null,
        primary key (id)
    );

    create table login_events (
        ts timestamp(6) not null,
        id uuid not null,
        user_id uuid,
        method varchar(20),
        outcome varchar(20),
        ip varchar(45),
        coarse_geo varchar(80),
        user_agent varchar(400),
        primary key (id)
    );

    create table madhhabs (
        id integer generated by default as identity,
        archived_at timestamp(6),
        name_ar varchar(100) not null,
        name_ckb varchar(100) not null,
        name_en varchar(100) not null,
        primary key (id)
    );

    create table media_assets (
        duration_ms integer,
        height integer,
        processing_attempts integer,
        width integer,
        created_at timestamp(6) not null,
        original_bytes bigint,
        purge_original_at timestamp(6),
        stored_bytes bigint,
        updated_at timestamp(6),
        id uuid not null,
        owner_id uuid not null,
        requested_tier varchar(16) check ((requested_tier in ('DATA_SAVER','STANDARD','HIGH'))),
        type varchar(16) not null check ((type in ('IMAGE','VIDEO','AUDIO','FILM','VIDEO_CLIP','DOCUMENT'))),
        status varchar(24) not null check ((status in ('PENDING','UPLOADING','PROCESSING','READY','FAILED_VALIDATION','FAILED_MODERATION','FAILED_PROCESSING'))),
        blurhash varchar(64),
        content_hash varchar(64),
        mime varchar(100),
        error_message varchar(300),
        primary key (id)
    );

    create table media_attachments (
        created_at timestamp(6) not null,
        asset_id uuid not null,
        surface varchar(32) not null,
        entity_key varchar(128) not null,
        primary key (asset_id, entity_key)
    );

    create table media_quotas (
        daily_uploads integer not null,
        enabled boolean not null,
        daily_bytes bigint not null,
        role varchar(20) not null check ((role in ('USER','RESEARCHER','SCHOLAR','MODERATOR','SUPPORT','ANALYST','ADMIN'))),
        primary key (role)
    );

    create table media_renditions (
        height integer,
        width integer,
        bytes bigint,
        label varchar(16) not null,
        media_id uuid not null,
        mime varchar(64),
        object_key text,
        url text,
        primary key (label, media_id)
    );

    create table message_requests (
        message_count integer not null,
        created_at timestamp(6) not null,
        first_message_id bigint not null,
        updated_at timestamp(6) not null,
        status varchar(10) not null check ((status in ('PENDING','ACCEPTED','DECLINED','BLOCKED'))),
        conversation_id uuid not null,
        created_by uuid,
        id uuid not null,
        recipient_id uuid not null,
        requester_id uuid not null,
        updated_by uuid,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        primary key (id),
        constraint uk_message_request_pair unique (recipient_id, requester_id)
    );

    create table message_stars (
        created_at timestamp(6) not null,
        message_id bigint not null,
        starred_at timestamp(6) not null,
        updated_at timestamp(6) not null,
        conversation_id uuid not null,
        created_by uuid,
        id uuid not null,
        updated_by uuid,
        user_id uuid not null,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        primary key (id),
        constraint uk_star_user_message unique (user_id, message_id)
    );

    create table metric_alerts (
        mean float(53) not null,
        sd float(53) not null,
        z float(53) not null,
        created_at timestamp(6) not null,
        value bigint not null,
        day varchar(10) not null,
        severity varchar(10) not null,
        id uuid not null,
        metric varchar(80) not null,
        primary key (id)
    );

    create table moderation_case_fields (
        max_score float(53),
        case_id uuid not null,
        id uuid not null,
        verdict varchar(20) check ((verdict in ('APPROVE','REVIEW','REJECT'))),
        max_label varchar(30),
        field_name varchar(60) not null,
        blocklist_hit varchar(100),
        scores text,
        text text not null,
        primary key (id)
    );

    create table moderation_cases (
        attempts integer not null,
        max_score float(53),
        revision integer not null,
        sla_breached boolean not null,
        applied_at timestamp(6),
        decided_at timestamp(6),
        hold_deadline timestamp(6) not null,
        notified_at timestamp(6),
        submitted_at timestamp(6) not null,
        author_id uuid,
        id uuid not null,
        status varchar(20) not null check ((status in ('PENDING','APPROVED','REJECTED','IN_REVIEW'))),
        entity_type varchar(30) not null check ((entity_type in ('POST','POST_COMMENT','STORY','STORY_POLL','RESEARCH','RESEARCH_COMMENT','QNA_QUESTION','QNA_ANSWER','CHAT_MESSAGE','CONVERSATION','CONTENT_ANNOTATION','MEDIA_IMAGE'))),
        max_label varchar(30),
        reason_code varchar(40),
        decided_by varchar(64),
        entity_ref varchar(64) not null,
        parent_ref varchar(64),
        model_version varchar(80),
        blocklist_hit varchar(100),
        apply_error varchar(300),
        reason varchar(500),
        primary key (id)
    );

    create table moderation_decisions (
        created_at timestamp(6) not null,
        actor_id uuid,
        id uuid not null,
        report_id uuid,
        target_type varchar(30) not null,
        action varchar(60) not null,
        target_ref varchar(64) not null,
        metadata varchar(500),
        reason varchar(500),
        primary key (id)
    );

    create table moderation_evidence (
        captured_at timestamp(6) not null,
        author_id uuid,
        captured_by uuid,
        id uuid not null,
        target_type varchar(30) not null,
        target_ref varchar(64) not null,
        media_refs text,
        payload text,
        primary key (id)
    );

    create table moderation_golden_cases (
        identity_hate smallint not null,
        insult smallint not null,
        obscene smallint not null,
        severe_toxic smallint not null,
        threat smallint not null,
        toxic smallint not null,
        added_at timestamp(6) not null,
        added_by uuid,
        id uuid not null,
        text_hash varchar(64) not null unique,
        note varchar(300),
        text text not null,
        primary key (id)
    );

    create table moderation_model_versions (
        gate_passed boolean,
        macro_f1 float(53),
        training_examples_count integer not null,
        validation_count integer not null,
        completed_at timestamp(6),
        promoted_at timestamp(6),
        trained_at timestamp(6) not null,
        id uuid not null,
        promoted_by uuid,
        requested_by uuid,
        status varchar(20) not null check ((status in ('TRAINING','EVALUATING','READY','SHADOW','ACTIVE','RETIRED','FAILED'))),
        version varchar(40) not null unique,
        job_id varchar(64),
        base_checkpoint varchar(200),
        artifact_path varchar(400),
        error varchar(500),
        gate_detail varchar(500),
        notes varchar(500),
        eval_metrics text,
        golden_report text,
        primary key (id)
    );

    create table moderation_settings (
        updated_at timestamp(6) not null,
        updated_by uuid,
        setting_key varchar(120) not null,
        setting_value varchar(200) not null,
        primary key (setting_key)
    );

    create table moderation_training_examples (
        identity_hate smallint not null,
        insult smallint not null,
        obscene smallint not null,
        severe_toxic smallint not null,
        threat smallint not null,
        toxic smallint not null,
        added_at timestamp(6) not null,
        added_by uuid,
        case_id uuid,
        id uuid not null,
        source varchar(30) not null check ((source in ('SEED_DATASET','ADMIN_MANUAL','ADMIN_CORRECTION','REVIEW_PROMOTION','USER_REPORT_CONFIRMED','ADMIN_IMPORT'))),
        trained_in_version varchar(40),
        text_hash varchar(64) not null unique,
        note varchar(300),
        text text not null,
        primary key (id)
    );

    create table notifications (
        is_read boolean not null,
        aggregate_count bigint not null,
        created_at timestamp(6) not null,
        read_at timestamp(6),
        updated_at timestamp(6) not null,
        actor_id uuid,
        created_by uuid,
        id uuid not null,
        last_actor_id uuid,
        resource_id uuid,
        updated_by uuid,
        user_id uuid not null,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        type varchar(40) not null check ((type in ('NEW_FOLLOWER','UNFOLLOWED','BLOCKED','UNBLOCKED','RESTRICTED','CONNECTION_REQUEST','CONNECTION_ACCEPTED','PUBLICATION_LIKED','PUBLICATION_COMMENTED','PUBLICATION_COMMENT_REACTED','PUBLICATION_CITED','RESEARCH_CONTRIBUTOR_ADDED','SYSTEM_MESSAGE','POST_NEW','POST_REACTED','POST_COMMENTED','POST_COMMENT_REPLIED','POST_MENTIONED','USER_MENTIONED','POST_COMMENT_REACTED','POST_SHARED','QUESTION_NEW','QUESTION_ANSWERED','ANSWER_REPLIED','ANSWER_REACTED','ANSWER_ACCEPTED','STORY_PUBLISHED','STORY_REACTED','STORY_REPLIED','SOUND_APPROVED','SOUND_REJECTED','NEW_MESSAGE','MESSAGE_REQUEST','ADDED_TO_GROUP','MESSAGE_MENTION','SYSTEM_ANNOUNCEMENT','ACCOUNT_WARNING','TRENDING_DIGEST','ADMIN_ANOMALY'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        resource_type varchar(60),
        group_key varchar(120),
        title varchar(200) not null,
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        body TEXT,
        primary key (id)
    );

    create table otp_challenges (
        attempts integer not null,
        consumed_at timestamp(6),
        created_at timestamp(6) not null,
        expires_at timestamp(6) not null,
        id uuid not null,
        purpose varchar(20) not null check ((purpose in ('LOGIN','PHONE_VERIFY','PHONE_CHANGE','EMAIL_CHANGE','EMAIL_VERIFY','PASSWORD_RESET','STEP_UP'))),
        ip varchar(45),
        code_hash varchar(64) not null,
        destination_hash varchar(64) not null,
        device_id varchar(128),
        primary key (id)
    );

    create table platform_announcements (
        active_since_days integer,
        audience_language varchar(8) check ((audience_language in ('AR','CKB','EN'))),
        completed_at timestamp(6),
        created_at timestamp(6) not null,
        delivered_count bigint,
        scheduled_at timestamp(6),
        targeted_count bigint,
        created_by uuid,
        id uuid not null,
        status varchar(16) not null check ((status in ('SCHEDULED','SENDING','SENT','FAILED','CANCELLED'))),
        audience_role varchar(20) check ((audience_role in ('USER','RESEARCHER','SCHOLAR','MODERATOR','SUPPORT','ANALYST','ADMIN'))),
        title varchar(200) not null,
        body text not null,
        primary key (id)
    );

    create table platform_keyword_hits (
        resolved boolean not null,
        created_at timestamp(6) not null,
        author_id uuid,
        id uuid not null,
        target_type varchar(30) not null,
        target_ref varchar(64) not null,
        keyword_normalized varchar(100) not null,
        primary key (id)
    );

    create table platform_keywords (
        created_at timestamp(6) not null,
        severity varchar(10) not null check ((severity in ('FLAG','BLOCK'))),
        added_by uuid,
        id uuid not null,
        keyword_display varchar(100) not null,
        keyword_normalized varchar(100) not null,
        note varchar(200),
        primary key (id),
        constraint uq_platform_keyword_norm unique (keyword_normalized)
    );

    create table policy_acceptances (
        accepted_at timestamp(6) not null,
        user_id uuid not null,
        policy_key varchar(40) not null,
        version varchar(40) not null,
        primary key (user_id, policy_key)
    );

    create table privacy_list_members (
        added_at timestamp(6) not null,
        list_id uuid not null,
        member_id uuid not null,
        primary key (list_id, member_id)
    );

    create table privacy_lists (
        created_at timestamp(6) not null,
        id uuid not null,
        owner_id uuid not null,
        type varchar(20) not null check ((type in ('CLOSE_FRIENDS','CUSTOM'))),
        name varchar(80) not null,
        primary key (id)
    );

    create table push_tokens (
        last_seen_at timestamp(6),
        id uuid not null,
        provider varchar(16) not null,
        sid uuid,
        user_id uuid not null,
        platform varchar(20),
        token varchar(512) not null,
        primary key (id),
        constraint uq_push_token unique (token)
    );

    create table qr_tokens (
        created_at timestamp(6) not null,
        rotated_at timestamp(6),
        id uuid not null,
        user_id uuid not null,
        opaque_token varchar(64) not null,
        primary key (id),
        constraint uq_qr_token_user unique (user_id),
        constraint uq_qr_token_opaque unique (opaque_token)
    );

    create table question_answers (
        is_accepted boolean not null,
        is_edited boolean not null,
        voice_duration_seconds integer,
        created_at timestamp(6) not null,
        deleted_at timestamp(6),
        edited_at timestamp(6),
        moderation_decided_at timestamp(6),
        published_at timestamp(6),
        reaction_count bigint not null,
        reply_count bigint not null,
        updated_at timestamp(6) not null,
        author_id uuid not null,
        created_by uuid,
        id uuid not null,
        parent_answer_id uuid,
        question_id uuid not null,
        reply_to_answer_id uuid,
        reply_to_user_id uuid,
        updated_by uuid,
        media_type varchar(20),
        moderation_status varchar(20) check ((moderation_status in ('PENDING','APPROVED','REJECTED','IN_REVIEW'))),
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        body TEXT not null,
        links TEXT,
        media_s3_key TEXT,
        media_thumbnail_s3_key TEXT,
        media_thumbnail_url TEXT,
        media_url TEXT,
        voice_s3_key TEXT,
        voice_url TEXT,
        primary key (id)
    );

    create table question_saves (
        created_at timestamp(6),
        question_id uuid not null,
        user_id uuid not null,
        collection_name varchar(100),
        primary key (question_id, user_id)
    );

    create table question_tags (
        question_id uuid not null,
        tag_name varchar(100)
    );

    create table question_views (
        first_viewed_at timestamp(6) not null,
        question_id uuid not null,
        user_id uuid not null,
        primary key (question_id, user_id)
    );

    create table questions (
        answers_locked boolean not null,
        max_answers integer,
        accepted_answer_count bigint not null,
        answer_count bigint not null,
        created_at timestamp(6) not null,
        deleted_at timestamp(6),
        moderation_decided_at timestamp(6),
        published_at timestamp(6),
        save_count bigint not null,
        share_count bigint not null,
        updated_at timestamp(6) not null,
        view_count bigint not null,
        author_id uuid not null,
        created_by uuid,
        id uuid not null,
        updated_by uuid,
        moderation_status varchar(20) check ((moderation_status in ('PENDING','APPROVED','REJECTED','IN_REVIEW'))),
        status varchar(20) not null check ((status in ('OPEN','ANSWERED','CLOSED','ARCHIVED'))),
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        title varchar(500) not null,
        body TEXT not null,
        keywords TEXT,
        primary key (id)
    );

    create table recovery_codes (
        created_at timestamp(6) not null,
        used_at timestamp(6),
        id uuid not null,
        user_id uuid not null,
        code_hash varchar(100) not null,
        primary key (id)
    );

    create table refresh_tokens (
        is_revoked boolean not null,
        created_at timestamp(6) not null,
        expires_at timestamp(6) not null,
        last_seen_at timestamp(6),
        revoked_at timestamp(6),
        trusted_until timestamp(6),
        updated_at timestamp(6) not null,
        created_by uuid,
        id uuid not null,
        sid uuid,
        updated_by uuid,
        user_id uuid not null,
        platform varchar(20),
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        ip_address varchar(45),
        updated_by_ip varchar(45),
        device_name varchar(120),
        device_fingerprint varchar(128),
        created_by_device varchar(300),
        device_info varchar(300),
        updated_by_device varchar(300),
        user_agent varchar(400),
        action_note varchar(500),
        token varchar(512) not null unique,
        primary key (id)
    );

    create table report_evidence (
        captured_at timestamp(6) not null,
        author_id uuid,
        id uuid not null,
        report_id uuid not null,
        target_type varchar(20) not null,
        entity_state varchar(60),
        target_ref varchar(64) not null,
        group_key varchar(80) not null,
        content_text text,
        media_refs text,
        primary key (id),
        constraint idx_report_evidence_group unique (group_key)
    );

    create table reports (
        acted_at timestamp(6),
        created_at timestamp(6) not null,
        triaged_at timestamp(6),
        updated_at timestamp(6) not null,
        actioned_by uuid,
        id uuid not null,
        reporter_id uuid not null,
        state varchar(16) not null check ((state in ('SUBMITTED','TRIAGED','ACTIONED','DISMISSED','APPEALED','UPHELD','REVERSED'))),
        target_id uuid,
        triaged_by uuid,
        target_type varchar(20) not null check ((target_type in ('USER','POST','COMMENT','RESEARCH','QUESTION','ANSWER','MESSAGE','STORY'))),
        reason varchar(24) not null check ((reason in ('SPAM','HARASSMENT','HATE_SPEECH','MISINFORMATION','NUDITY_SEXUAL','VIOLENCE','IMPERSONATION','SELF_HARM','COPYRIGHT','OTHER'))),
        resolution varchar(24) check ((resolution in ('NONE','WARNING_ISSUED','CONTENT_REMOVED','ACCOUNT_SUSPENDED','NO_ACTION'))),
        target_ref varchar(64),
        group_key varchar(80) not null,
        details varchar(1000),
        moderator_note varchar(1000),
        primary key (id)
    );

    create table research_comment_likes (
        created_at timestamp(6),
        comment_id uuid not null,
        user_id uuid not null,
        reaction_type varchar(20) check ((reaction_type in ('LIKE'))),
        primary key (comment_id, user_id)
    );

    create table research_comments (
        is_edited boolean not null,
        is_hidden boolean not null,
        voice_duration_seconds integer,
        created_at timestamp(6) not null,
        deleted_at timestamp(6),
        edited_at timestamp(6),
        hidden_at timestamp(6),
        like_count bigint not null,
        moderation_decided_at timestamp(6),
        reply_count bigint not null,
        updated_at timestamp(6) not null,
        created_by uuid,
        hidden_by_user_id uuid,
        id uuid not null,
        parent_id uuid,
        research_id uuid not null,
        updated_by uuid,
        user_id uuid not null,
        moderation_status varchar(20) check ((moderation_status in ('PENDING','APPROVED','REJECTED','IN_REVIEW'))),
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        content TEXT,
        media_s3_key TEXT,
        media_thumbnail_s3_key TEXT,
        media_thumbnail_url varchar(255),
        media_type varchar(255),
        media_url varchar(255),
        voice_s3_key TEXT,
        voice_url varchar(255),
        primary key (id)
    );

    create table research_contributors (
        display_order integer not null,
        created_at timestamp(6) not null,
        updated_at timestamp(6) not null,
        created_by uuid,
        id uuid not null,
        research_id uuid not null,
        updated_by uuid,
        user_id uuid not null,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        role varchar(30) not null check ((role in ('CO_AUTHOR','ADVISOR','REVIEWER','TRANSLATOR','EDITOR','CONTRIBUTOR'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        contribution_note varchar(500),
        primary key (id),
        constraint uk_rcontrib_research_user unique (research_id, user_id)
    );

    create table research_downloads (
        created_at timestamp(6) not null,
        updated_at timestamp(6) not null,
        created_by uuid,
        id uuid not null,
        media_id uuid,
        research_id uuid not null,
        updated_by uuid,
        user_id uuid,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        ip_address varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        primary key (id)
    );

    create table research_flags (
        created_at timestamp(6) not null,
        resolved_at timestamp(6),
        flagged_by uuid,
        id uuid not null,
        research_id uuid not null,
        type varchar(20) not null check ((type in ('PLAGIARISM','QUALITY'))),
        note varchar(500),
        resolution_note varchar(500),
        primary key (id)
    );

    create table research_media (
        display_order integer not null,
        duration_seconds integer,
        height_px integer,
        width_px integer,
        created_at timestamp(6) not null,
        file_size bigint not null,
        updated_at timestamp(6) not null,
        created_by uuid,
        id uuid not null,
        media_asset_id uuid,
        research_id uuid not null,
        updated_by uuid,
        media_type varchar(20) not null check ((media_type in ('IMAGE','VIDEO','AUDIO','DOCUMENT','SPREADSHEET','DATASET','CODE','ARCHIVE','OTHER'))),
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        mime_type varchar(100) not null,
        alt_text varchar(300),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        caption varchar(500),
        original_file_name varchar(500) not null,
        file_url TEXT not null,
        s3_key TEXT not null,
        thumbnail_s3_key TEXT,
        thumbnail_url TEXT,
        primary key (id)
    );

    create table research_reactions (
        created_at timestamp(6) not null,
        updated_at timestamp(6) not null,
        created_by uuid,
        research_id uuid not null,
        updated_by uuid,
        user_id uuid not null,
        reaction_type varchar(20) not null check ((reaction_type in ('LIKE'))),
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        primary key (research_id, user_id)
    );

    create table research_saves (
        created_at timestamp(6) not null,
        updated_at timestamp(6) not null,
        created_by uuid,
        research_id uuid not null,
        updated_by uuid,
        user_id uuid not null,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        collection_name varchar(100),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        primary key (research_id, user_id)
    );

    create table research_sources (
        display_order integer not null,
        created_at timestamp(6) not null,
        file_size bigint,
        updated_at timestamp(6) not null,
        created_by uuid,
        id uuid not null,
        research_id uuid not null,
        updated_by uuid,
        isbn varchar(20),
        source_type varchar(20) not null check ((source_type in ('URL','ISBN','MEDIA_FILE','MANUAL'))),
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        mime_type varchar(100),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        original_file_name varchar(500),
        title varchar(500) not null,
        citation_text TEXT,
        file_url TEXT,
        s3_key TEXT,
        url TEXT,
        primary key (id)
    );

    create table research_tags (
        created_at timestamp(6) not null,
        updated_at timestamp(6) not null,
        created_by uuid,
        id uuid not null,
        research_id uuid not null,
        updated_by uuid,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        tag_name varchar(100) not null,
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        primary key (id),
        constraint uq_research_tag unique (research_id, tag_name)
    );

    create table research_views (
        first_viewed_at timestamp(6) not null,
        research_id uuid not null,
        user_id uuid not null,
        primary key (research_id, user_id)
    );

    create table researches (
        comments_enabled boolean not null,
        downloads_enabled boolean not null,
        video_promo_duration_seconds integer,
        citation_count bigint not null,
        comment_count bigint not null,
        created_at timestamp(6) not null,
        deleted_at timestamp(6),
        download_count bigint not null,
        irc_sequence_number bigint unique,
        moderation_decided_at timestamp(6),
        published_at timestamp(6),
        reaction_count bigint not null,
        save_count bigint not null,
        scheduled_publish_at timestamp(6),
        share_count bigint not null,
        updated_at timestamp(6) not null,
        version bigint not null,
        view_count bigint not null,
        body_format varchar(16) check ((body_format in ('PLAIN','MARKDOWN','HTML'))),
        created_by uuid,
        id uuid not null,
        researcher_id uuid not null,
        updated_by uuid,
        moderation_status varchar(20) check ((moderation_status in ('PENDING','APPROVED','REJECTED','IN_REVIEW'))),
        status varchar(20) not null check ((status in ('DRAFT','PUBLISHED','ARCHIVED','RETRACTED'))),
        visibility varchar(20) not null check ((visibility in ('PUBLIC','FOLLOWERS_ONLY','PRIVATE'))),
        irc_id varchar(30) unique,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        share_token varchar(32) unique,
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        title varchar(500) not null,
        slug varchar(600) not null unique,
        abstract_html TEXT,
        abstract_text TEXT not null,
        citation TEXT,
        cover_image_s3_key TEXT,
        cover_image_url TEXT,
        description TEXT not null,
        description_html TEXT,
        keywords TEXT,
        video_promo_s3_key TEXT,
        video_promo_thumbnail_s3_key TEXT,
        video_promo_thumbnail_url TEXT,
        video_promo_url TEXT,
        primary key (id)
    );

    create table scheduled_messages (
        silent boolean not null default false not null,
        created_at timestamp(6) not null,
        reply_to_id bigint,
        scheduled_at timestamp(6) not null,
        sent_message_id bigint,
        updated_at timestamp(6) not null,
        status varchar(10) not null check ((status in ('PENDING','SENT','CANCELLED','FAILED'))),
        conversation_id uuid not null,
        created_by uuid,
        id uuid not null,
        sender_id uuid not null,
        type varchar(16) not null,
        updated_by uuid,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        client_nonce varchar(64) not null,
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        body TEXT,
        media jsonb,
        primary key (id)
    );

    create table settings_audit (
        created_at timestamp(6) not null,
        id uuid not null,
        user_id uuid not null,
        ip varchar(45),
        setting_key varchar(120) not null,
        new_value text,
        old_value text,
        primary key (id)
    );

    create table suggestion_dismissals (
        dismissed_at timestamp(6) with time zone not null,
        candidate_id uuid not null,
        user_id uuid not null,
        primary key (candidate_id, user_id)
    );

    create table topics (
        id integer generated by default as identity,
        archived_at timestamp(6),
        name_ar varchar(150) not null,
        name_ckb varchar(150) not null,
        name_en varchar(150) not null,
        primary key (id)
    );

    create table trending_tag_overrides (
        pinned_rank integer,
        created_at timestamp(6) not null,
        expires_at timestamp(6),
        revoked_at timestamp(6),
        type varchar(10) not null check ((type in ('PIN','BAN'))),
        created_by uuid,
        id uuid not null,
        scope varchar(20) not null,
        tag_normalized varchar(100) not null,
        reason varchar(500),
        primary key (id)
    );

    create table upload_sessions (
        total_chunks integer not null,
        chunk_bytes bigint not null,
        created_at timestamp(6) with time zone not null,
        expires_at timestamp(6) with time zone not null,
        total_bytes bigint not null,
        id uuid not null,
        owner_id uuid not null,
        surface varchar(40) not null,
        file_name varchar(512) not null,
        mime varchar(255),
        primary key (id)
    );

    create table user_attachments (
        created_at timestamp(6) not null,
        file_size bigint not null,
        updated_at timestamp(6) not null,
        created_by uuid,
        id uuid not null,
        profile_id uuid not null,
        updated_by uuid,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        file_type varchar(50) not null,
        created_by_device varchar(300),
        description varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        file_name varchar(255) not null,
        file_url TEXT not null,
        s3_key TEXT,
        primary key (id)
    );

    create table user_authorities (
        created_at timestamp(6) not null,
        updated_at timestamp(6) not null,
        created_by uuid,
        id uuid not null,
        updated_by uuid,
        user_id uuid not null,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        authority varchar(100) not null,
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        primary key (id)
    );

    create table user_blocks (
        blocked_at timestamp(6) not null,
        created_at timestamp(6) not null,
        updated_at timestamp(6) not null,
        blocked_id uuid not null,
        blocker_id uuid not null,
        created_by uuid,
        updated_by uuid,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        constraint uk_user_blocks primary key (blocker_id, blocked_id)
    );

    create table user_contact_hashes (
        created_at timestamp(6) with time zone not null,
        id uuid not null,
        kind varchar(16) not null,
        owner_id uuid not null,
        hash varchar(64) not null,
        primary key (id),
        constraint uq_contact_hash_owner_hash_kind unique (owner_id, hash, kind)
    );

    create table user_contacts (
        is_public boolean not null,
        created_at timestamp(6) not null,
        updated_at timestamp(6) not null,
        created_by uuid,
        id uuid not null,
        profile_id uuid not null,
        updated_by uuid,
        platform varchar(20) not null check ((platform in ('TELEGRAM','WHATSAPP','EMAIL','PHONE','VIBER','SIGNAL','SKYPE','OTHER'))),
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        value varchar(200) not null,
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        primary key (id)
    );

    create table user_discoverability (
        by_email boolean not null default true not null,
        by_phone boolean not null default true not null,
        by_qr boolean not null default true not null,
        by_username boolean not null default true not null,
        indexable boolean not null default true not null,
        user_id uuid not null,
        primary key (user_id)
    );

    create table user_dnd (
        days_mask int not null default 0 not null,
        enabled boolean not null default false not null,
        end_time time(0),
        start_time time(0),
        mute_until timestamp(6),
        user_id uuid not null,
        timezone varchar(40) not null default 'UTC' not null,
        primary key (user_id)
    );

    create table user_first_events (
        first_content_at timestamp(6),
        first_follow_at timestamp(6),
        first_seen timestamp(6),
        profile_completed_at timestamp(6),
        user_id uuid not null,
        primary key (user_id)
    );

    create table user_follows (
        created_at timestamp(6) not null,
        followed_at timestamp(6) not null,
        updated_at timestamp(6) not null,
        created_by uuid,
        follower_id uuid not null,
        following_id uuid not null,
        updated_by uuid,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        constraint uk_user_follows primary key (follower_id, following_id)
    );

    create table user_invites (
        created_at timestamp(6) not null,
        expires_at timestamp(6) not null,
        revoked_at timestamp(6),
        used_at timestamp(6),
        id uuid not null,
        invited_by uuid not null,
        role varchar(20) not null check ((role in ('USER','RESEARCHER','SCHOLAR','MODERATOR','SUPPORT','ANALYST','ADMIN'))),
        token varchar(64) not null unique,
        email varchar(255) not null,
        primary key (id)
    );

    create table user_links (
        display_order integer not null,
        is_public boolean not null,
        created_at timestamp(6) not null,
        updated_at timestamp(6) not null,
        created_by uuid,
        id uuid not null,
        profile_id uuid not null,
        updated_by uuid,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        platform varchar(30) not null check ((platform in ('FACEBOOK','TWITTER','INSTAGRAM','LINKEDIN','YOUTUBE','GITHUB','ORCID','RESEARCHGATE','GOOGLE_SCHOLAR','TELEGRAM','PERSONAL_WEBSITE','OTHER'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        description varchar(200) not null,
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        url TEXT not null,
        primary key (id)
    );

    create table user_mutes (
        created_at timestamp(6) not null,
        muted_id uuid not null,
        muter_id uuid not null,
        primary key (muted_id, muter_id)
    );

    create table user_notification_prefs (
        enabled boolean not null,
        channel varchar(16) not null check ((channel in ('PUSH','IN_APP','EMAIL','SMS','DESKTOP'))),
        id uuid not null,
        user_id uuid not null,
        event_type varchar(40) not null,
        primary key (id),
        constraint uq_notif_pref unique (user_id, event_type, channel)
    );

    create table user_presence_policy (
        last_seen_policy varchar(16) not null default 'EVERYONE' not null check ((last_seen_policy in ('EVERYONE','FRIENDS','NOBODY'))),
        online_status_policy varchar(16) not null default 'EVERYONE' not null check ((online_status_policy in ('EVERYONE','FRIENDS','NOBODY'))),
        user_id uuid not null,
        primary key (user_id)
    );

    create table user_privacy (
        user_id uuid not null,
        privacy jsonb,
        primary key (user_id)
    );

    create table user_profiles (
        fatwa_count integer not null,
        is_for_hire boolean not null,
        is_profile_locked boolean not null,
        madhhab_id integer,
        research_count integer not null,
        content_language varchar(5) not null check ((content_language in ('AR','CKB','EN'))),
        created_at timestamp(6) not null,
        follower_count bigint not null,
        following_count bigint not null,
        profile_views bigint not null,
        updated_at timestamp(6) not null,
        avatar_media_id uuid,
        cover_media_id uuid,
        created_by uuid,
        id uuid not null,
        updated_by uuid,
        user_id uuid not null unique,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        display_name varchar(120),
        academic_title varchar(150),
        institution_name varchar(200),
        location varchar(200),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        avatar_s3_key TEXT,
        avatar_thumb_url TEXT,
        avatar_url TEXT,
        cover_image_s3_key TEXT,
        cover_image_url TEXT,
        profile_bio TEXT,
        self_describer TEXT,
        website_url TEXT,
        primary key (id)
    );

    create table user_restrictions (
        created_at timestamp(6) not null,
        restricted_at timestamp(6) not null,
        updated_at timestamp(6) not null,
        created_by uuid,
        restricted_id uuid not null,
        restrictor_id uuid not null,
        updated_by uuid,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        constraint uk_user_restrictions primary key (restrictor_id, restricted_id)
    );

    create table user_settings (
        settings_version int not null default 0 not null,
        created_at timestamp(6) not null,
        updated_at timestamp(6) not null,
        created_by uuid,
        updated_by uuid,
        user_id uuid not null,
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        accessibility jsonb,
        appearance jsonb,
        media jsonb,
        messages jsonb,
        primary key (user_id)
    );

    create table user_strikes (
        expires_at timestamp(6) not null,
        issued_at timestamp(6) not null,
        id uuid not null,
        report_id uuid,
        user_id uuid not null,
        reason varchar(200),
        primary key (id)
    );

    create table user_topic_specializations (
        display_order integer not null,
        topic_id integer not null,
        user_id uuid not null,
        primary key (topic_id, user_id)
    );

    create table users (
        email_mentions_enabled boolean not null,
        email_notifications_enabled boolean not null,
        email_social_enabled boolean not null,
        email_system_enabled boolean not null,
        email_trending_enabled boolean not null default true not null,
        is_account_non_expired boolean not null,
        is_account_non_locked boolean not null,
        is_credentials_non_expired boolean not null,
        is_enabled boolean not null,
        two_factor_enabled boolean not null,
        preferred_language varchar(5) not null check ((preferred_language in ('AR','CKB','EN'))),
        created_at timestamp(6) not null,
        deleted_at timestamp(6),
        email_verified_at timestamp(6),
        last_login_at timestamp(6),
        phone_verified_at timestamp(6),
        two_factor_last_step bigint,
        updated_at timestamp(6) not null,
        created_by uuid,
        id uuid not null,
        updated_by uuid,
        orcid_id varchar(20),
        phone_e164 varchar(20),
        role varchar(20) not null check ((role in ('USER','RESEARCHER','SCHOLAR','MODERATOR','SUPPORT','ANALYST','ADMIN'))),
        last_action varchar(30) check ((last_action in ('CREATE','UPDATE','DELETE','LOGIN','LOGOUT','FOLLOW','UNFOLLOW','BLOCK','UNBLOCK','RESTRICT','UNRESTRICT','UPLOAD','PASSWORD_CHANGE','EMAIL_VERIFY','TOKEN_REFRESH'))),
        timezone varchar(40),
        created_by_ip varchar(45),
        updated_by_ip varchar(45),
        username varchar(50) not null unique,
        phone_hmac varchar(64),
        fname varchar(80) not null,
        lname varchar(80) not null,
        created_by_device varchar(300),
        updated_by_device varchar(300),
        action_note varchar(500),
        email varchar(255) not null unique,
        password varchar(255),
        two_factor_secret varchar(255),
        primary key (id)
    );

    create index idx_deletion_user_status 
       on account_deletion_requests (user_id, status);

    create index idx_breakglass_target 
       on admin_breakglass_cases (target_user_id, status);

    create index idx_saved_view_admin 
       on admin_saved_log_views (admin_id);

    create index idx_aattach_answer 
       on answer_attachments (answer_id);

    create index idx_aattach_type 
       on answer_attachments (media_type);

    create index idx_areaction_answer 
       on answer_reactions (answer_id);

    create index idx_areaction_user 
       on answer_reactions (user_id);

    create index idx_asource_answer 
       on answer_sources (answer_id);

    create index idx_consent_user_time 
       on consent_events (user_id, occurred_at);

    create index idx_consent_user_scope 
       on consent_events (user_id, scope);

    create index idx_draft_user 
       on conversation_drafts (user_id);

    create index idx_invite_conversation 
       on conversation_invites (conversation_id);

    create index idx_member_inbox 
       on conversation_members (user_id, archived);

    create index idx_member_conversation 
       on conversation_members (conversation_id);

    create index idx_pin_conversation 
       on conversation_pins (conversation_id);

    create index idx_conversation_last_msg 
       on conversations (last_message_at desc);

    create index idx_conversation_owner 
       on conversations (owner_id);

    create index idx_dead_letter_status 
       on dead_letters (status, received_at);

    create index idx_email_log_time 
       on email_send_log (created_at);

    create index idx_email_log_recipient 
       on email_send_log (recipient_id, created_at);

    create index idx_export_job_user 
       on export_jobs (user_id, created_at);

    create index idx_hidden_keyword_user 
       on hidden_keywords (user_id);

    create index idx_hidden_user 
       on hidden_messages (user_id);

    create index idx_job_run_name 
       on job_runs (job_name, started_at);

    create index idx_job_run_time 
       on job_runs (started_at);

    create index idx_legal_hold_status 
       on legal_holds (status, opened_at);

    create index idx_alert_firing_time 
       on log_alert_firings (fired_at);

    create index idx_login_event_user 
       on login_events (user_id, ts);

    create index idx_login_event_outcome 
       on login_events (user_id, outcome);

    create index idx_login_event_ip 
       on login_events (ip, ts);

    create index idx_media_owner 
       on media_assets (owner_id, created_at);

    create index idx_media_hash 
       on media_assets (content_hash);

    create index idx_media_status 
       on media_assets (status);

    create index idx_media_attachment_asset 
       on media_attachments (asset_id);

    create index idx_rendition_object_key 
       on media_renditions (object_key);

    create index idx_request_inbox 
       on message_requests (recipient_id, status, created_at desc);

    create index idx_star_user 
       on message_stars (user_id, starred_at desc);

    create index idx_metric_alert_day 
       on metric_alerts (day, metric);

    create index idx_mod_field_case 
       on moderation_case_fields (case_id);

    create index idx_mod_case_status_deadline 
       on moderation_cases (status, hold_deadline);

    create index idx_mod_case_target 
       on moderation_cases (entity_type, entity_ref);

    create index idx_mod_case_author 
       on moderation_cases (author_id, submitted_at);

    create index idx_mod_case_queue 
       on moderation_cases (status, max_score);

    create index idx_mod_decision_target 
       on moderation_decisions (target_type, target_ref);

    create index idx_mod_decision_time 
       on moderation_decisions (created_at);

    create index idx_mod_evidence_target 
       on moderation_evidence (target_type, target_ref);

    create index idx_mod_version_status 
       on moderation_model_versions (status);

    create index idx_mod_version_trained 
       on moderation_model_versions (trained_at);

    create index idx_mod_train_source 
       on moderation_training_examples (source, added_at);

    create index idx_mod_train_added 
       on moderation_training_examples (added_at);

    create index idx_notif_user 
       on notifications (user_id);

    create index idx_notif_is_read 
       on notifications (user_id, is_read);

    create index idx_notif_actor 
       on notifications (actor_id);

    create index idx_notif_group 
       on notifications (user_id, group_key, is_read);

    create index idx_otp_dest 
       on otp_challenges (destination_hash, purpose);

    create index idx_otp_expires 
       on otp_challenges (expires_at);

    create index idx_kw_hit_open 
       on platform_keyword_hits (resolved, created_at);

    create index idx_kw_hit_keyword 
       on platform_keyword_hits (keyword_normalized, created_at);

    create index idx_privacy_member_member 
       on privacy_list_members (member_id);

    create index idx_privacy_list_owner 
       on privacy_lists (owner_id);

    create index idx_push_token_user 
       on push_tokens (user_id);

    create index idx_qr_token_opaque 
       on qr_tokens (opaque_token);

    create index idx_qanswer_question 
       on question_answers (question_id);

    create index idx_qanswer_author 
       on question_answers (author_id);

    create index idx_qanswer_deleted 
       on question_answers (deleted_at);

    create index idx_qanswer_parent 
       on question_answers (parent_answer_id);

    create index idx_qanswer_moderation 
       on question_answers (moderation_status);

    create index idx_qsave_question 
       on question_saves (question_id);

    create index idx_qsave_user 
       on question_saves (user_id);

    create index idx_qsave_user_collection 
       on question_saves (user_id, collection_name);

    create index idx_qtag_name 
       on question_tags (tag_name);

    create index idx_question_view_user 
       on question_views (user_id);

    create index idx_question_view_question 
       on question_views (question_id);

    create index idx_question_author 
       on questions (author_id);

    create index idx_question_status 
       on questions (status);

    create index idx_question_deleted 
       on questions (deleted_at);

    create index idx_question_moderation 
       on questions (moderation_status);

    create index idx_recovery_code_user 
       on recovery_codes (user_id);

    create index idx_refresh_token_user 
       on refresh_tokens (user_id);

    create index idx_refresh_token_value 
       on refresh_tokens (token);

    create index idx_report_reporter 
       on reports (reporter_id, created_at);

    create index idx_report_target 
       on reports (target_id, reason);

    create index idx_report_group 
       on reports (group_key);

    create index idx_report_state 
       on reports (state, created_at);

    create index idx_rcomment_like_user 
       on research_comment_likes (user_id);

    create index idx_rcomment_research 
       on research_comments (research_id);

    create index idx_rcomment_user 
       on research_comments (user_id);

    create index idx_rcomment_parent 
       on research_comments (parent_id);

    create index idx_rcomment_deleted 
       on research_comments (deleted_at);

    create index idx_rcontrib_research 
       on research_contributors (research_id);

    create index idx_rcontrib_user 
       on research_contributors (user_id);

    create index idx_rdownload_research 
       on research_downloads (research_id);

    create index idx_rdownload_user 
       on research_downloads (user_id);

    create index idx_research_flag_target 
       on research_flags (research_id);

    create index idx_research_flag_open 
       on research_flags (resolved_at, created_at);

    create index idx_rmedia_research 
       on research_media (research_id);

    create index idx_rmedia_type 
       on research_media (media_type);

    create index idx_rreaction_research 
       on research_reactions (research_id);

    create index idx_rreaction_user 
       on research_reactions (user_id);

    create index idx_rsave_research 
       on research_saves (research_id);

    create index idx_rsave_user 
       on research_saves (user_id);

    create index idx_rsource_research 
       on research_sources (research_id);

    create index idx_rtag_research 
       on research_tags (research_id);

    create index idx_rtag_name 
       on research_tags (tag_name);

    create index idx_research_view_user 
       on research_views (user_id);

    create index idx_research_view_research 
       on research_views (research_id);

    create index idx_research_researcher 
       on researches (researcher_id);

    create index idx_research_status 
       on researches (status);

    create index idx_research_published_at 
       on researches (published_at);

    create index idx_research_slug 
       on researches (slug);

    create index idx_research_deleted 
       on researches (deleted_at);

    create index idx_research_irc_id 
       on researches (irc_id);

    create index idx_research_share_token 
       on researches (share_token);

    create index idx_scheduled_due 
       on scheduled_messages (status, scheduled_at);

    create index idx_scheduled_conversation 
       on scheduled_messages (conversation_id);

    create index idx_scheduled_sender 
       on scheduled_messages (sender_id);

    create index idx_settings_audit_user 
       on settings_audit (user_id, created_at);

    create index idx_trending_override_active 
       on trending_tag_overrides (revoked_at, scope);

    create index idx_upload_sessions_owner 
       on upload_sessions (owner_id);

    create index idx_upload_sessions_expires 
       on upload_sessions (expires_at);

    create index idx_attachment_profile 
       on user_attachments (profile_id);

    create index idx_authority_user 
       on user_authorities (user_id);

    create index idx_block_blocker 
       on user_blocks (blocker_id);

    create index idx_block_blocked 
       on user_blocks (blocked_id);

    create index idx_contact_hash_lookup 
       on user_contact_hashes (hash, kind);

    create index idx_contact_hash_owner 
       on user_contact_hashes (owner_id, kind);

    create index idx_contact_profile 
       on user_contacts (profile_id);

    create index idx_follow_follower 
       on user_follows (follower_id);

    create index idx_follow_following 
       on user_follows (following_id);

    create index idx_follow_following_at 
       on user_follows (following_id, followed_at desc);

    create index idx_follow_follower_at 
       on user_follows (follower_id, followed_at desc);

    create index idx_user_invite_email 
       on user_invites (email);

    create index idx_link_profile 
       on user_links (profile_id);

    create index idx_notif_pref_user 
       on user_notification_prefs (user_id);

    create index idx_profile_user 
       on user_profiles (user_id);

    create index idx_profile_madhhab 
       on user_profiles (madhhab_id);

    create index idx_restrict_restrictor 
       on user_restrictions (restrictor_id);

    create index idx_restrict_restricted 
       on user_restrictions (restricted_id);

    create index idx_strike_user 
       on user_strikes (user_id, expires_at);

    create index idx_strike_expiry 
       on user_strikes (expires_at);

    create index idx_user_email 
       on users (email);

    create index idx_user_username 
       on users (username);

    create index idx_user_deleted 
       on users (deleted_at);

    create index idx_user_role 
       on users (role);

    alter table if exists answer_attachments 
       add constraint fk_aattach_answer 
       foreign key (answer_id) 
       references question_answers;

    alter table if exists answer_reactions 
       add constraint fk_areaction_answer 
       foreign key (answer_id) 
       references question_answers;

    alter table if exists answer_reactions 
       add constraint fk_areaction_user 
       foreign key (user_id) 
       references users;

    alter table if exists answer_sources 
       add constraint fk_asource_answer 
       foreign key (answer_id) 
       references question_answers;

    alter table if exists close_friends 
       add constraint FK3up7lbu0aecb9bbo4mg4iwvcw 
       foreign key (friend_id) 
       references users;

    alter table if exists close_friends 
       add constraint FKecs7hmao8q2us50pbru2ptgdm 
       foreign key (owner_id) 
       references users;

    alter table if exists conversation_members 
       add constraint fk_member_conversation 
       foreign key (conversation_id) 
       references conversations;

    alter table if exists moderation_case_fields 
       add constraint fk_mod_field_case 
       foreign key (case_id) 
       references moderation_cases;

    alter table if exists notifications 
       add constraint fk_notification_actor 
       foreign key (actor_id) 
       references users;

    alter table if exists notifications 
       add constraint fk_notification_last_actor 
       foreign key (last_actor_id) 
       references users;

    alter table if exists notifications 
       add constraint fk_notification_user 
       foreign key (user_id) 
       references users;

    alter table if exists question_answers 
       add constraint fk_qanswer_author 
       foreign key (author_id) 
       references users;

    alter table if exists question_answers 
       add constraint fk_qanswer_parent 
       foreign key (parent_answer_id) 
       references question_answers;

    alter table if exists question_answers 
       add constraint fk_qanswer_question 
       foreign key (question_id) 
       references questions;

    alter table if exists question_saves 
       add constraint fk_qsave_question 
       foreign key (question_id) 
       references questions;

    alter table if exists question_saves 
       add constraint fk_qsave_user 
       foreign key (user_id) 
       references users;

    alter table if exists question_tags 
       add constraint FKee6kn1hbh2ka2qj64bv30esbw 
       foreign key (question_id) 
       references questions;

    alter table if exists questions 
       add constraint fk_question_author 
       foreign key (author_id) 
       references users;

    alter table if exists refresh_tokens 
       add constraint fk_refresh_token_user 
       foreign key (user_id) 
       references users;

    alter table if exists research_comment_likes 
       add constraint FKno2oiat3tw9v5ybhfx0gayglc 
       foreign key (comment_id) 
       references research_comments;

    alter table if exists research_comment_likes 
       add constraint FKtrewdkllkjmk3qmk6xpg1e14q 
       foreign key (user_id) 
       references users;

    alter table if exists research_comments 
       add constraint fk_rcomment_hidden_by 
       foreign key (hidden_by_user_id) 
       references users;

    alter table if exists research_comments 
       add constraint fk_rcomment_parent 
       foreign key (parent_id) 
       references research_comments;

    alter table if exists research_comments 
       add constraint fk_rcomment_research 
       foreign key (research_id) 
       references researches;

    alter table if exists research_comments 
       add constraint fk_rcomment_user 
       foreign key (user_id) 
       references users;

    alter table if exists research_contributors 
       add constraint fk_rcontrib_research 
       foreign key (research_id) 
       references researches;

    alter table if exists research_contributors 
       add constraint fk_rcontrib_user 
       foreign key (user_id) 
       references users;

    alter table if exists research_downloads 
       add constraint fk_rdownload_media 
       foreign key (media_id) 
       references research_media;

    alter table if exists research_downloads 
       add constraint fk_rdownload_research 
       foreign key (research_id) 
       references researches;

    alter table if exists research_downloads 
       add constraint fk_rdownload_user 
       foreign key (user_id) 
       references users;

    alter table if exists research_media 
       add constraint fk_rmedia_research 
       foreign key (research_id) 
       references researches;

    alter table if exists research_reactions 
       add constraint fk_rreaction_research 
       foreign key (research_id) 
       references researches;

    alter table if exists research_reactions 
       add constraint fk_rreaction_user 
       foreign key (user_id) 
       references users;

    alter table if exists research_saves 
       add constraint fk_rsave_research 
       foreign key (research_id) 
       references researches;

    alter table if exists research_saves 
       add constraint fk_rsave_user 
       foreign key (user_id) 
       references users;

    alter table if exists research_sources 
       add constraint fk_rsource_research 
       foreign key (research_id) 
       references researches;

    alter table if exists research_tags 
       add constraint fk_rtag_research 
       foreign key (research_id) 
       references researches;

    alter table if exists researches 
       add constraint fk_research_researcher 
       foreign key (researcher_id) 
       references users;

    alter table if exists user_attachments 
       add constraint fk_attachment_profile 
       foreign key (profile_id) 
       references user_profiles;

    alter table if exists user_authorities 
       add constraint fk_authority_user 
       foreign key (user_id) 
       references users;

    alter table if exists user_blocks 
       add constraint fk_block_blocked 
       foreign key (blocked_id) 
       references users;

    alter table if exists user_blocks 
       add constraint fk_block_blocker 
       foreign key (blocker_id) 
       references users;

    alter table if exists user_contacts 
       add constraint fk_contact_profile 
       foreign key (profile_id) 
       references user_profiles;

    alter table if exists user_follows 
       add constraint fk_follow_follower 
       foreign key (follower_id) 
       references users;

    alter table if exists user_follows 
       add constraint fk_follow_following 
       foreign key (following_id) 
       references users;

    alter table if exists user_links 
       add constraint fk_link_profile 
       foreign key (profile_id) 
       references user_profiles;

    alter table if exists user_profiles 
       add constraint fk_profile_madhhab 
       foreign key (madhhab_id) 
       references madhhabs;

    alter table if exists user_profiles 
       add constraint fk_profile_user 
       foreign key (user_id) 
       references users;

    alter table if exists user_restrictions 
       add constraint fk_restriction_restricted 
       foreign key (restricted_id) 
       references users;

    alter table if exists user_restrictions 
       add constraint fk_restriction_restrictor 
       foreign key (restrictor_id) 
       references users;

    alter table if exists user_topic_specializations 
       add constraint fk_spec_profile 
       foreign key (user_id) 
       references user_profiles;

    alter table if exists user_topic_specializations 
       add constraint fk_spec_topic 
       foreign key (topic_id) 
       references topics;
