package com.Anagh_Goel.gatekeeper.analytics.repository;

import com.Anagh_Goel.gatekeeper.analytics.document.AccessEventDocument;
import org.springframework.data.mongodb.repository.MongoRepository;

public interface AccessEventRepository extends MongoRepository<AccessEventDocument, String> {
}
