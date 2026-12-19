package com.monimo.api.common.error

import org.springframework.dao.NonTransientDataAccessException

// ClickHouse 가 읽는 양 상한(max_rows_to_read · max_bytes_to_read)을 넘어 거절한 조회 (#289). 다시 해도 같으니 503 이 아니라 422
class QueryTooLargeException(message: String, cause: Throwable) : NonTransientDataAccessException(message, cause)
