CREATE TABLE submission_requests (
    operation text NOT NULL,
    request_key text NOT NULL,
    request_body jsonb NOT NULL,
    resource_id bigint,
    PRIMARY KEY (operation, request_key)
);
