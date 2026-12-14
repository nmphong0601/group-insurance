package vn.com.group.insurance.common.repository;

import jp.xet.sparwings.spring.data.repository.BatchReadableRepository;
import jp.xet.sparwings.spring.data.repository.BatchWritableRepository;
import jp.xet.sparwings.spring.data.repository.ScannableRepository;
import org.springframework.data.repository.NoRepositoryBean;

import java.io.Serializable;

/**
 * Generic Database Repository interface that combines scanning, batch reading, and batch writing capabilities.
 * Extends from ScannableRepository, BatchReadableRepository, and BatchWritableRepository.
 *
 * @param <E>  the entity type
 * @param <ID> the entity identifier type, must be Serializable
 */
@NoRepositoryBean
public interface DbRepository<E, ID extends Serializable>
        extends ScannableRepository<E, ID>,
        BatchReadableRepository<E, ID>,
        BatchWritableRepository<E, ID> {

    /**
     * Invokes a stored procedure without parameters using JPA.
     *
     * @param procedureName the stored procedure name
     */
    void call(String procedureName);

    /**
     * Invokes a stored procedure using the given parameter bean or {@code Map} via JPA,
     * populating any {@code @Out}, {@code @InOut}, and {@code @ResultSet} fields.
     *
     * @param procedureName the stored procedure name
     * @param parameter     the parameter object or {@code Map}, or {@code null}
     */
    void call(String procedureName, Object parameter);
}
