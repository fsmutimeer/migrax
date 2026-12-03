package org.migrax.hibernate.keyunique;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** Shopizer's pattern: the id column also says unique. */
@Entity
@Table(name = "product")
public class Product {
  @Id
  @Column(name = "product_id", unique = true, nullable = false)
  private Long id;

  @Column(unique = true)
  private String sku;
}
