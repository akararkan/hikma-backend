-- Recreates the call and live-stream tables dropped by changeset 006-drop-call-and-stream-tables.
-- Used only by that changeset's rollback. The tables belonged to features removed from Nibras.
CREATE TABLE call_participants (
    created_at timestamp(6) without time zone NOT NULL,
    joined_at timestamp(6) with time zone,
    left_at timestamp(6) with time zone,
    updated_at timestamp(6) without time zone NOT NULL,
    state character varying(10) NOT NULL,
    call_id uuid NOT NULL,
    created_by uuid,
    id uuid NOT NULL,
    updated_by uuid,
    user_id uuid NOT NULL,
    last_action character varying(30),
    created_by_ip character varying(45),
    updated_by_ip character varying(45),
    created_by_device character varying(300),
    updated_by_device character varying(300),
    action_note character varying(500),
    CONSTRAINT call_participants_last_action_check CHECK (((last_action)::text = ANY ((ARRAY['CREATE'::character varying, 'UPDATE'::character varying, 'DELETE'::character varying, 'LOGIN'::character varying, 'LOGOUT'::character varying, 'FOLLOW'::character varying, 'UNFOLLOW'::character varying, 'BLOCK'::character varying, 'UNBLOCK'::character varying, 'RESTRICT'::character varying, 'UNRESTRICT'::character varying, 'UPLOAD'::character varying, 'PASSWORD_CHANGE'::character varying, 'EMAIL_VERIFY'::character varying, 'TOKEN_REFRESH'::character varying])::text[]))),
    CONSTRAINT call_participants_state_check CHECK (((state)::text = ANY ((ARRAY['INVITED'::character varying, 'JOINED'::character varying, 'DECLINED'::character varying, 'LEFT'::character varying])::text[])))
);
CREATE TABLE call_sessions (
    answered_at timestamp(6) with time zone,
    created_at timestamp(6) without time zone NOT NULL,
    ended_at timestamp(6) with time zone,
    started_at timestamp(6) with time zone NOT NULL,
    type character varying(8) NOT NULL,
    updated_at timestamp(6) without time zone NOT NULL,
    status character varying(12) NOT NULL,
    conversation_id uuid NOT NULL,
    created_by uuid,
    id uuid NOT NULL,
    initiator_id uuid NOT NULL,
    updated_by uuid,
    last_action character varying(30),
    end_reason character varying(40),
    created_by_ip character varying(45),
    updated_by_ip character varying(45),
    created_by_device character varying(300),
    updated_by_device character varying(300),
    action_note character varying(500),
    CONSTRAINT call_sessions_last_action_check CHECK (((last_action)::text = ANY ((ARRAY['CREATE'::character varying, 'UPDATE'::character varying, 'DELETE'::character varying, 'LOGIN'::character varying, 'LOGOUT'::character varying, 'FOLLOW'::character varying, 'UNFOLLOW'::character varying, 'BLOCK'::character varying, 'UNBLOCK'::character varying, 'RESTRICT'::character varying, 'UNRESTRICT'::character varying, 'UPLOAD'::character varying, 'PASSWORD_CHANGE'::character varying, 'EMAIL_VERIFY'::character varying, 'TOKEN_REFRESH'::character varying])::text[]))),
    CONSTRAINT call_sessions_status_check CHECK (((status)::text = ANY ((ARRAY['RINGING'::character varying, 'ONGOING'::character varying, 'ENDED'::character varying, 'DECLINED'::character varying, 'MISSED'::character varying, 'CANCELLED'::character varying])::text[]))),
    CONSTRAINT call_sessions_type_check CHECK (((type)::text = ANY ((ARRAY['VOICE'::character varying, 'VIDEO'::character varying])::text[])))
);
CREATE TABLE live_streams (
    peak_viewer_count integer NOT NULL,
    recording_enabled boolean DEFAULT false NOT NULL,
    viewer_count integer NOT NULL,
    created_at timestamp(6) without time zone NOT NULL,
    ended_at timestamp(6) with time zone,
    started_at timestamp(6) with time zone NOT NULL,
    updated_at timestamp(6) without time zone NOT NULL,
    status character varying(10) NOT NULL,
    recording_status character varying(12),
    created_by uuid,
    host_id uuid NOT NULL,
    id uuid NOT NULL,
    updated_by uuid,
    last_action character varying(30),
    created_by_ip character varying(45),
    updated_by_ip character varying(45),
    stream_key character varying(64) NOT NULL,
    title character varying(140) NOT NULL,
    created_by_device character varying(300),
    updated_by_device character varying(300),
    action_note character varying(500),
    description character varying(500),
    moderation_status character varying(20),
    CONSTRAINT live_streams_last_action_check CHECK (((last_action)::text = ANY ((ARRAY['CREATE'::character varying, 'UPDATE'::character varying, 'DELETE'::character varying, 'LOGIN'::character varying, 'LOGOUT'::character varying, 'FOLLOW'::character varying, 'UNFOLLOW'::character varying, 'BLOCK'::character varying, 'UNBLOCK'::character varying, 'RESTRICT'::character varying, 'UNRESTRICT'::character varying, 'UPLOAD'::character varying, 'PASSWORD_CHANGE'::character varying, 'EMAIL_VERIFY'::character varying, 'TOKEN_REFRESH'::character varying])::text[]))),
    CONSTRAINT live_streams_status_check CHECK (((status)::text = ANY ((ARRAY['LIVE'::character varying, 'ENDED'::character varying])::text[])))
);
CREATE TABLE stream_gift_tallies (
    gift_count integer NOT NULL,
    coins bigint NOT NULL,
    created_at timestamp(6) without time zone NOT NULL,
    last_gift_at timestamp(6) with time zone,
    updated_at timestamp(6) without time zone NOT NULL,
    created_by uuid,
    id uuid NOT NULL,
    stream_id uuid NOT NULL,
    updated_by uuid,
    user_id uuid NOT NULL,
    last_action character varying(30),
    created_by_ip character varying(45),
    updated_by_ip character varying(45),
    created_by_device character varying(300),
    updated_by_device character varying(300),
    action_note character varying(500),
    CONSTRAINT stream_gift_tallies_last_action_check CHECK (((last_action)::text = ANY ((ARRAY['CREATE'::character varying, 'UPDATE'::character varying, 'DELETE'::character varying, 'LOGIN'::character varying, 'LOGOUT'::character varying, 'FOLLOW'::character varying, 'UNFOLLOW'::character varying, 'BLOCK'::character varying, 'UNBLOCK'::character varying, 'RESTRICT'::character varying, 'UNRESTRICT'::character varying, 'UPLOAD'::character varying, 'PASSWORD_CHANGE'::character varying, 'EMAIL_VERIFY'::character varying, 'TOKEN_REFRESH'::character varying])::text[])))
);
CREATE TABLE stream_guests (
    muted boolean NOT NULL,
    created_at timestamp(6) without time zone NOT NULL,
    joined_at timestamp(6) with time zone,
    left_at timestamp(6) with time zone,
    requested_at timestamp(6) with time zone,
    updated_at timestamp(6) without time zone NOT NULL,
    status character varying(12) NOT NULL,
    created_by uuid,
    id uuid NOT NULL,
    stream_id uuid NOT NULL,
    updated_by uuid,
    user_id uuid NOT NULL,
    last_action character varying(30),
    publish_path character varying(40),
    created_by_ip character varying(45),
    updated_by_ip character varying(45),
    publish_key character varying(64),
    created_by_device character varying(300),
    updated_by_device character varying(300),
    action_note character varying(500),
    CONSTRAINT stream_guests_last_action_check CHECK (((last_action)::text = ANY ((ARRAY['CREATE'::character varying, 'UPDATE'::character varying, 'DELETE'::character varying, 'LOGIN'::character varying, 'LOGOUT'::character varying, 'FOLLOW'::character varying, 'UNFOLLOW'::character varying, 'BLOCK'::character varying, 'UNBLOCK'::character varying, 'RESTRICT'::character varying, 'UNRESTRICT'::character varying, 'UPLOAD'::character varying, 'PASSWORD_CHANGE'::character varying, 'EMAIL_VERIFY'::character varying, 'TOKEN_REFRESH'::character varying])::text[]))),
    CONSTRAINT stream_guests_status_check CHECK (((status)::text = ANY ((ARRAY['REQUESTED'::character varying, 'INVITED'::character varying, 'ACTIVE'::character varying, 'REMOVED'::character varying, 'DECLINED'::character varying])::text[])))
);
CREATE TABLE stream_viewers (
    active boolean NOT NULL,
    created_at timestamp(6) without time zone NOT NULL,
    joined_at timestamp(6) with time zone,
    left_at timestamp(6) with time zone,
    updated_at timestamp(6) without time zone NOT NULL,
    created_by uuid,
    id uuid NOT NULL,
    stream_id uuid NOT NULL,
    updated_by uuid,
    user_id uuid NOT NULL,
    last_action character varying(30),
    created_by_ip character varying(45),
    updated_by_ip character varying(45),
    created_by_device character varying(300),
    updated_by_device character varying(300),
    action_note character varying(500),
    CONSTRAINT stream_viewers_last_action_check CHECK (((last_action)::text = ANY ((ARRAY['CREATE'::character varying, 'UPDATE'::character varying, 'DELETE'::character varying, 'LOGIN'::character varying, 'LOGOUT'::character varying, 'FOLLOW'::character varying, 'UNFOLLOW'::character varying, 'BLOCK'::character varying, 'UNBLOCK'::character varying, 'RESTRICT'::character varying, 'UNRESTRICT'::character varying, 'UPLOAD'::character varying, 'PASSWORD_CHANGE'::character varying, 'EMAIL_VERIFY'::character varying, 'TOKEN_REFRESH'::character varying])::text[])))
);
ALTER TABLE ONLY call_participants
    ADD CONSTRAINT call_participants_pkey PRIMARY KEY (id);
ALTER TABLE ONLY call_sessions
    ADD CONSTRAINT call_sessions_pkey PRIMARY KEY (id);
ALTER TABLE ONLY live_streams
    ADD CONSTRAINT live_streams_pkey PRIMARY KEY (id);
ALTER TABLE ONLY stream_gift_tallies
    ADD CONSTRAINT stream_gift_tallies_pkey PRIMARY KEY (id);
ALTER TABLE ONLY stream_guests
    ADD CONSTRAINT stream_guests_pkey PRIMARY KEY (id);
ALTER TABLE ONLY stream_viewers
    ADD CONSTRAINT stream_viewers_pkey PRIMARY KEY (id);
ALTER TABLE ONLY call_participants
    ADD CONSTRAINT uk_call_participant UNIQUE (call_id, user_id);
ALTER TABLE ONLY stream_gift_tallies
    ADD CONSTRAINT uk_stream_gift_tally UNIQUE (stream_id, user_id);
ALTER TABLE ONLY stream_guests
    ADD CONSTRAINT uk_stream_guest UNIQUE (stream_id, user_id);
ALTER TABLE ONLY stream_viewers
    ADD CONSTRAINT uk_stream_viewer UNIQUE (stream_id, user_id);
CREATE INDEX idx_call_conversation ON call_sessions USING btree (conversation_id);
CREATE INDEX idx_call_status ON call_sessions USING btree (status);
CREATE INDEX idx_stream_gift_tally_board ON stream_gift_tallies USING btree (stream_id, coins);
CREATE INDEX idx_stream_guest_path ON stream_guests USING btree (publish_path);
CREATE INDEX idx_stream_guest_status ON stream_guests USING btree (stream_id, status);
CREATE INDEX idx_stream_host ON live_streams USING btree (host_id);
CREATE INDEX idx_stream_status ON live_streams USING btree (status);
CREATE INDEX idx_stream_viewer_active ON stream_viewers USING btree (stream_id, active);
