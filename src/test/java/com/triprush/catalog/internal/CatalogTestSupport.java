package com.triprush.catalog.internal;

import org.springframework.aop.framework.Advised;
import org.springframework.context.ApplicationContext;

/** Test-only access to the detail cache owner, so other modules' tests can reset it between seeds. */
public final class CatalogTestSupport {
    private CatalogTestSupport() {
    }

    public static void invalidateDetailCache(ApplicationContext context) throws Exception {
        Object bean = context.getBean("stayCatalogService");
        StayCatalogService service = (StayCatalogService) (bean instanceof Advised advised
                ? advised.getTargetSource().getTarget() : bean);
        service.invalidateAll();
    }
}
