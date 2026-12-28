-- 建库基线（单源）：当前 schema 全量（pg_dump --schema-only 形态）+ root 种子数据
-- 后续 schema 演进从 V2 起以增量迁移递增。
-- flyway_schema_history 由 Flyway 自管，不入基线。

--
-- PostgreSQL database dump
--

-- Dumped from database version 17.5
-- Dumped by pg_dump version 17.5

SET statement_timeout = 0;
SET lock_timeout = 0;
SET idle_in_transaction_session_timeout = 0;
SET transaction_timeout = 0;
SET client_encoding = 'UTF8';
SET standard_conforming_strings = on;
SELECT pg_catalog.set_config('search_path', '', false);
SET check_function_bodies = false;
SET xmloption = content;
SET client_min_messages = warning;
SET row_security = off;

--
-- Name: pg_trgm; Type: EXTENSION; Schema: -; Owner: -
--

CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA public;


--
-- Name: EXTENSION pg_trgm; Type: COMMENT; Schema: -; Owner: -
--

COMMENT ON EXTENSION pg_trgm IS 'text similarity measurement and index searching based on trigrams';


--
-- Name: vector; Type: EXTENSION; Schema: -; Owner: -
--

CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public;


--
-- Name: EXTENSION vector; Type: COMMENT; Schema: -; Owner: -
--

COMMENT ON EXTENSION vector IS 'vector data type and ivfflat and hnsw access methods';


--
-- Name: memories_search_text(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.memories_search_text() RETURNS trigger
    LANGUAGE plpgsql
    AS $$

BEGIN

  NEW.search_text := lower(NEW.name || ' ' || NEW.doc || ' ' || COALESCE(

    (SELECT string_agg(e #>> '{}', ' ')

     FROM jsonb_array_elements(COALESCE(NEW.meta->'keywords', '[]'::jsonb)) e), ''));

  NEW.search_head := left(NEW.search_text, 400);

  NEW.search_terms := array(

    SELECT DISTINCT t FROM (

      SELECT m[1] AS t FROM regexp_matches(NEW.search_text, '[a-z0-9]+', 'g') m

      UNION ALL

      SELECT substr(r, g, 1) FROM (SELECT m[1] AS r FROM regexp_matches(NEW.search_text, '[㐀-鿿]+', 'g') m) runs,

           generate_series(1, length(r)) g

      UNION ALL

      SELECT substr(r, g, 2) FROM (SELECT m[1] AS r FROM regexp_matches(NEW.search_text, '[㐀-鿿]+', 'g') m) runs,

           generate_series(1, length(r) - 1) g

    ) x);

  RETURN NEW;

END;

$$;


--
-- Name: verbatim_search_terms(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.verbatim_search_terms() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
  s TEXT;
BEGIN
  s := lower(NEW.text);
  NEW.search_head := left(s, 400);
  NEW.search_terms := array(
    SELECT DISTINCT t FROM (
      SELECT m[1] AS t FROM regexp_matches(s, '[a-z0-9]+', 'g') m
      UNION ALL
      SELECT substr(r, g, 1) FROM (SELECT m[1] AS r FROM regexp_matches(NEW.text, '[㐀-鿿]+', 'g') m) runs,
           generate_series(1, length(r)) g
      UNION ALL
      SELECT substr(r, g, 2) FROM (SELECT m[1] AS r FROM regexp_matches(NEW.text, '[㐀-鿿]+', 'g') m) runs,
           generate_series(1, length(r) - 1) g
    ) x);
  RETURN NEW;
END;
$$;


SET default_tablespace = '';

SET default_table_access_method = heap;

--
-- Name: audit_log; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.audit_log (
    id bigint NOT NULL,
    event text NOT NULL,
    mem_id text,
    name text,
    kind text,
    hit boolean NOT NULL,
    context_id text,
    hits integer,
    created_at bigint NOT NULL,
    source character varying(64)
);


--
-- Name: audit_log_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.audit_log ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.audit_log_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Name: closeout_event; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.closeout_event (
    event_id bigint NOT NULL,
    context_id text NOT NULL,
    project_id text,
    payload jsonb DEFAULT '{}'::jsonb NOT NULL,
    status text DEFAULT 'pending'::text NOT NULL,
    attempts integer DEFAULT 0 NOT NULL,
    claimed_at bigint,
    claimed_by text,
    consumed_at bigint,
    result jsonb,
    delivered_at bigint,
    created_at bigint NOT NULL
);


--
-- Name: closeout_event_event_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.closeout_event ALTER COLUMN event_id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.closeout_event_event_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Name: contexts; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.contexts (
    context_id text NOT NULL,
    parent_id text,
    layer text NOT NULL,
    label text DEFAULT ''::text NOT NULL,
    created_at bigint NOT NULL
);


--
-- Name: memories; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.memories (
    mem_id text NOT NULL,
    context_id text NOT NULL,
    kind text NOT NULL,
    name text,
    doc text DEFAULT ''::text NOT NULL,
    value text DEFAULT ''::text NOT NULL,
    meta jsonb DEFAULT '{}'::jsonb NOT NULL,
    version integer DEFAULT 1 NOT NULL,
    status text DEFAULT 'active'::text NOT NULL,
    emb_status text DEFAULT 'pending'::text NOT NULL,
    emb_model text,
    created_at bigint NOT NULL,
    updated_at bigint NOT NULL,
    search_text text,
    search_terms text[],
    search_head text
);


--
-- Name: memories_vec; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.memories_vec (
    mem_id text NOT NULL,
    embedding public.vector(2560) NOT NULL
);


--
-- Name: memories_verbatim; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.memories_verbatim (
    vb_id text NOT NULL,
    context_id text NOT NULL,
    seq integer NOT NULL,
    ts bigint NOT NULL,
    turn_role text NOT NULL,
    text text NOT NULL,
    meta jsonb DEFAULT '{}'::jsonb NOT NULL,
    emb_status text DEFAULT 'pending'::text NOT NULL,
    emb_model text,
    search_terms text[],
    search_head text,
    created_at bigint NOT NULL
);


--
-- Name: outbox_event; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.outbox_event (
    event_id bigint NOT NULL,
    mem_id text NOT NULL,
    event_type text DEFAULT 'index'::text NOT NULL,
    status text DEFAULT 'pending'::text NOT NULL,
    retry_count integer DEFAULT 0 NOT NULL,
    next_retry_at bigint,
    created_at bigint NOT NULL,
    processed_at bigint
);


--
-- Name: outbox_event_event_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.outbox_event ALTER COLUMN event_id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.outbox_event_event_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Name: review_queue; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.review_queue (
    id bigint NOT NULL,
    mem_id text NOT NULL,
    reason text DEFAULT 'forget'::text NOT NULL,
    status text DEFAULT 'pending'::text NOT NULL,
    created_at bigint NOT NULL,
    decided_at bigint
);


--
-- Name: review_queue_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.review_queue ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.review_queue_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Name: sched_run; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.sched_run (
    run_id text NOT NULL,
    task_id text NOT NULL,
    trigger_kind text NOT NULL,
    status text NOT NULL,
    started_at bigint NOT NULL,
    finished_at bigint NOT NULL,
    output text DEFAULT ''::text NOT NULL,
    failure_reason text,
    flow_snapshot text,
    llm_breakdown jsonb,
    skills jsonb
);


--
-- Name: session_eval; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.session_eval (
    context_id text NOT NULL,
    evaluated_at bigint NOT NULL
);


--
-- Name: verbatim_outbox; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.verbatim_outbox (
    event_id bigint NOT NULL,
    vb_id text NOT NULL,
    event_type text DEFAULT 'index'::text NOT NULL,
    status text DEFAULT 'pending'::text NOT NULL,
    retry_count integer DEFAULT 0 NOT NULL,
    next_retry_at bigint,
    created_at bigint NOT NULL,
    processed_at bigint
);


--
-- Name: verbatim_outbox_event_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.verbatim_outbox ALTER COLUMN event_id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.verbatim_outbox_event_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Name: verbatim_vec; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.verbatim_vec (
    vb_id text NOT NULL,
    embedding public.vector(2560) NOT NULL
);


--
-- Name: audit_log audit_log_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.audit_log
    ADD CONSTRAINT audit_log_pkey PRIMARY KEY (id);


--
-- Name: closeout_event closeout_event_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.closeout_event
    ADD CONSTRAINT closeout_event_pkey PRIMARY KEY (event_id);


--
-- Name: contexts contexts_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.contexts
    ADD CONSTRAINT contexts_pkey PRIMARY KEY (context_id);


--
-- Name: memories memories_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.memories
    ADD CONSTRAINT memories_pkey PRIMARY KEY (mem_id);


--
-- Name: memories_vec memories_vec_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.memories_vec
    ADD CONSTRAINT memories_vec_pkey PRIMARY KEY (mem_id);


--
-- Name: memories_verbatim memories_verbatim_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.memories_verbatim
    ADD CONSTRAINT memories_verbatim_pkey PRIMARY KEY (vb_id);


--
-- Name: outbox_event outbox_event_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.outbox_event
    ADD CONSTRAINT outbox_event_pkey PRIMARY KEY (event_id);


--
-- Name: review_queue review_queue_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.review_queue
    ADD CONSTRAINT review_queue_pkey PRIMARY KEY (id);


--
-- Name: sched_run sched_run_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.sched_run
    ADD CONSTRAINT sched_run_pkey PRIMARY KEY (run_id);


--
-- Name: session_eval session_eval_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_eval
    ADD CONSTRAINT session_eval_pkey PRIMARY KEY (context_id);


--
-- Name: verbatim_outbox verbatim_outbox_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.verbatim_outbox
    ADD CONSTRAINT verbatim_outbox_pkey PRIMARY KEY (event_id);


--
-- Name: verbatim_vec verbatim_vec_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.verbatim_vec
    ADD CONSTRAINT verbatim_vec_pkey PRIMARY KEY (vb_id);


--
-- Name: idx_audit_event_time; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_audit_event_time ON public.audit_log USING btree (event, created_at);


--
-- Name: idx_closeout_inflight; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX idx_closeout_inflight ON public.closeout_event USING btree (context_id) WHERE (status = ANY (ARRAY['pending'::text, 'claimed'::text]));


--
-- Name: idx_closeout_ready; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_closeout_ready ON public.closeout_event USING btree (event_id) WHERE (status = ANY (ARRAY['pending'::text, 'claimed'::text]));


--
-- Name: idx_closeout_replay; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_closeout_replay ON public.closeout_event USING btree (project_id, consumed_at) WHERE ((delivered_at IS NULL) AND (status = ANY (ARRAY['done'::text, 'failed'::text])));


--
-- Name: idx_ctx_parent; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_ctx_parent ON public.contexts USING btree (parent_id);


--
-- Name: idx_mem_doc_trgm; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_mem_doc_trgm ON public.memories USING gin (doc public.gin_trgm_ops);


--
-- Name: idx_mem_name; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX idx_mem_name ON public.memories USING btree (context_id, name) WHERE ((name IS NOT NULL) AND (status <> 'destroyed'::text));


--
-- Name: idx_mem_sched; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_mem_sched ON public.memories USING btree (name, mem_id) WHERE jsonb_exists(meta, 'schedule'::text);


--
-- Name: idx_mem_scope; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_mem_scope ON public.memories USING btree (context_id, kind, status);


--
-- Name: idx_mem_search_head_trgm; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_mem_search_head_trgm ON public.memories USING gist (search_head public.gist_trgm_ops (siglen='64'));


--
-- Name: idx_mem_search_terms; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_mem_search_terms ON public.memories USING gin (search_terms);


--
-- Name: idx_mem_vec_hnsw; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_mem_vec_hnsw ON public.memories_vec USING hnsw (((embedding)::public.halfvec(2560)) public.halfvec_cosine_ops);


--
-- Name: idx_outbox_pending; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_outbox_pending ON public.outbox_event USING btree (status, event_id);


--
-- Name: idx_review_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_review_status ON public.review_queue USING btree (status, id);


--
-- Name: idx_sched_run_task; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_sched_run_task ON public.sched_run USING btree (task_id, started_at DESC, run_id DESC);


--
-- Name: idx_vb_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_vb_created ON public.memories_verbatim USING btree (created_at);


--
-- Name: idx_vb_ctx_seq; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX idx_vb_ctx_seq ON public.memories_verbatim USING btree (context_id, seq);


--
-- Name: idx_vb_ctx_ts; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_vb_ctx_ts ON public.memories_verbatim USING btree (context_id, ts);


--
-- Name: idx_vb_search_head_trgm; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_vb_search_head_trgm ON public.memories_verbatim USING gist (search_head public.gist_trgm_ops (siglen='64'));


--
-- Name: idx_vb_search_terms; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_vb_search_terms ON public.memories_verbatim USING gin (search_terms);


--
-- Name: idx_vb_ts; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_vb_ts ON public.memories_verbatim USING btree (ts);


--
-- Name: idx_vb_vec_hnsw; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_vb_vec_hnsw ON public.verbatim_vec USING hnsw (((embedding)::public.halfvec(2560)) public.halfvec_cosine_ops);


--
-- Name: idx_vboutbox_pending; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_vboutbox_pending ON public.verbatim_outbox USING btree (status, event_id);


--
-- Name: memories trg_memories_search_text; Type: TRIGGER; Schema: public; Owner: -
--

CREATE TRIGGER trg_memories_search_text BEFORE INSERT OR UPDATE OF name, doc, meta ON public.memories FOR EACH ROW EXECUTE FUNCTION public.memories_search_text();


--
-- Name: memories_verbatim trg_vb_search_terms; Type: TRIGGER; Schema: public; Owner: -
--

CREATE TRIGGER trg_vb_search_terms BEFORE INSERT OR UPDATE OF text ON public.memories_verbatim FOR EACH ROW EXECUTE FUNCTION public.verbatim_search_terms();


--
-- Name: memories_vec memories_vec_mem_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.memories_vec
    ADD CONSTRAINT memories_vec_mem_id_fkey FOREIGN KEY (mem_id) REFERENCES public.memories(mem_id) ON DELETE CASCADE;


--
-- Name: verbatim_vec verbatim_vec_vb_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.verbatim_vec
    ADD CONSTRAINT verbatim_vec_vb_id_fkey FOREIGN KEY (vb_id) REFERENCES public.memories_verbatim(vb_id) ON DELETE CASCADE;


--
-- PostgreSQL database dump complete
--

-- 种子：全局根 context（固定时间戳，基线可复现）
INSERT INTO public.contexts (context_id, parent_id, layer, label, created_at)
VALUES ('/root', NULL, 'root', '全局根', 1787097600000);
