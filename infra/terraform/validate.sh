#!/bin/sh
# Static validation for the Terraform configuration (no AWS account needed).
# Runs inside the official Terraform image from the repo root:
#
#   docker run --rm --entrypoint /bin/sh \
#     -v "${PWD}/infra/terraform:/src:ro" \
#     -v "${PWD}/backend/src/main/resources/db/schema.sql:/schema.sql:ro" \
#     hashicorp/terraform:1.9.8 /src/validate.sh
#
# The module reads backend/src/main/resources/db/schema.sql through a
# repo-relative path, so the repo layout is recreated in /repo first.
set -e

mkdir -p /repo/infra/terraform /repo/backend/src/main/resources/db
cp -r /src/. /repo/infra/terraform/
cp /schema.sql /repo/backend/src/main/resources/db/schema.sql
cd /repo/infra/terraform

echo '--- terraform fmt -check ---'
terraform fmt -check -recursive -diff

echo '--- terraform init (no backend, no state) ---'
terraform init -backend=false -input=false -no-color

echo '--- terraform validate ---'
terraform validate -no-color

echo '--- lock file checksums ---'
grep -c 'h1:' .terraform.lock.hcl || true
