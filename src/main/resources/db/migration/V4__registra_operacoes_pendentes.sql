-- Uma intenção precede o efeito externo. Não contém credenciais, URLs de sessão ou conteúdo.
-- A mesma chave impede reservar outro ID para a repetição de uma criação incerta.
CREATE TABLE pending_sync (
    mapping_id INTEGER NOT NULL REFERENCES folder_mappings(id) ON DELETE CASCADE,
    relative_path TEXT NOT NULL,
    operation VARCHAR(12) NOT NULL,
    drive_file_id VARCHAR(100) NOT NULL,
    parent_id VARCHAR(100),
    export_mime_type TEXT,
    remote_modified_ms BIGINT,
    local_modified_ms BIGINT,
    local_size BIGINT,
    sha256 VARCHAR(64),
    PRIMARY KEY (mapping_id, relative_path)
);
