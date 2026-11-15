package com.washflow.application.routes;

import static io.javalin.apibuilder.ApiBuilder.get;
import static io.javalin.apibuilder.ApiBuilder.patch;
import static io.javalin.apibuilder.ApiBuilder.post;

import com.washflow.application.AppConfig;
import com.washflow.application.adapters.JavalinRouteAdapter;
import com.washflow.application.modules.CustomerModule;
import com.washflow.application.modules.ScheduleModule;
import com.washflow.application.modules.ServiceOrderModule;
import com.washflow.application.routes.requests.FinalizeServiceOrderRequest;
import com.washflow.application.routes.requests.ScheduleServiceOrderRequest;
import com.washflow.application.routes.requests.StartServiceOrderRequest;
import com.washflow.domain.entities.serviceorder.ServiceOrder;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import org.jdbi.v3.core.Jdbi;

public final class ServiceOrderRoutes {

  private static final String BASE_PATH = "/api/service-orders";
  private static final String BY_ID_PATH = BASE_PATH + "/{id}";
  private static final String CUSTOMER_SERVICE_ORDERS_PATH = "/api/customers/{id}/service-orders";

  private ServiceOrderRoutes() {}

  /** Called from inside {@code config.routes.apiBuilder(...)} in Application. */
  public static void register(Jdbi jdbi, AppConfig appConfig) {
    registerSchedule(jdbi, appConfig);
    registerCheckIn(jdbi, appConfig);
    registerAssignWasher(jdbi);
    registerStart(jdbi);
    registerComplete(jdbi, appConfig);
    registerFinalize(jdbi);
    registerGetById(jdbi);
    registerListByCustomer(jdbi);
  }

  @OpenApi(
      path = BASE_PATH,
      methods = HttpMethod.POST,
      summary = "Schedule a new service order",
      tags = {"Service Orders"},
      requestBody =
          @OpenApiRequestBody(content = @OpenApiContent(from = ScheduleServiceOrderRequest.class)),
      responses = {
        @OpenApiResponse(status = "200", content = @OpenApiContent(from = ServiceOrder.class)),
        @OpenApiResponse(
            status = "400",
            description =
                "Missing/malformed field, outside Manaus business hours (Mon-Sat 08:00-18:00), or"
                    + " under 30min lead time"),
        @OpenApiResponse(status = "404", description = "Vehicle or service price not found"),
        @OpenApiResponse(status = "409", description = "Time slot fully booked")
      })
  private static void registerSchedule(Jdbi jdbi, AppConfig appConfig) {
    post(
        BASE_PATH,
        JavalinRouteAdapter.adapt(ScheduleModule.scheduleServiceOrderController(jdbi, appConfig)));
  }

  @OpenApi(
      path = BY_ID_PATH,
      methods = HttpMethod.PATCH,
      summary = "Check a vehicle into the yard (AGENDADO -> AGUARDANDO_PATIO)",
      tags = {"Service Orders"},
      pathParams = @OpenApiParam(name = "id", type = String.class, required = true),
      responses = {
        @OpenApiResponse(status = "200", content = @OpenApiContent(from = ServiceOrder.class)),
        @OpenApiResponse(status = "400", description = "Malformed service order id"),
        @OpenApiResponse(status = "404", description = "Service order not found"),
        @OpenApiResponse(
            status = "409",
            description =
                "Not in AGENDADO status, booked for another day (SERVICE_ORDER_NOT_FOR_TODAY)"
                    + " or the lava-jato is closed now (YARD_CLOSED)")
      })
  private static void registerCheckIn(Jdbi jdbi, AppConfig appConfig) {
    patch(
        BY_ID_PATH + "/check-in",
        JavalinRouteAdapter.adapt(
            ServiceOrderModule.checkInServiceOrderController(jdbi, appConfig)));
  }

  @OpenApi(
      path = BY_ID_PATH + "/washer",
      methods = HttpMethod.PATCH,
      summary = "Reserve the car for a washer, or give it back to the shared queue (manager)",
      tags = {"Service Orders"},
      pathParams = @OpenApiParam(name = "id", type = String.class, required = true),
      responses = {
        @OpenApiResponse(status = "200", content = @OpenApiContent(from = ServiceOrder.class)),
        @OpenApiResponse(status = "400", description = "Not an active washer of this lava-jato"),
        @OpenApiResponse(status = "404", description = "Service order not found"),
        @OpenApiResponse(status = "409", description = "The wash already started")
      })
  private static void registerAssignWasher(Jdbi jdbi) {
    patch(
        BY_ID_PATH + "/washer",
        JavalinRouteAdapter.adapt(ServiceOrderModule.assignWasherController(jdbi)));
  }

  @OpenApi(
      path = BY_ID_PATH,
      methods = HttpMethod.PATCH,
      summary = "Assign a washer and start washing (AGUARDANDO_PATIO -> EM_LAVAGEM)",
      tags = {"Service Orders"},
      pathParams = @OpenApiParam(name = "id", type = String.class, required = true),
      requestBody =
          @OpenApiRequestBody(content = @OpenApiContent(from = StartServiceOrderRequest.class)),
      responses = {
        @OpenApiResponse(status = "200", content = @OpenApiContent(from = ServiceOrder.class)),
        @OpenApiResponse(status = "400", description = "Missing or malformed field"),
        @OpenApiResponse(status = "404", description = "Service order not found"),
        @OpenApiResponse(
            status = "409",
            description = "Service order not in AGUARDANDO_PATIO status")
      })
  private static void registerStart(Jdbi jdbi) {
    patch(
        BY_ID_PATH + "/start",
        JavalinRouteAdapter.adapt(ServiceOrderModule.startServiceOrderController(jdbi)));
  }

  @OpenApi(
      path = BY_ID_PATH,
      methods = HttpMethod.PATCH,
      summary = "Finish washing, vehicle ready for pickup (EM_LAVAGEM -> PRONTO)",
      tags = {"Service Orders"},
      pathParams = @OpenApiParam(name = "id", type = String.class, required = true),
      responses = {
        @OpenApiResponse(status = "200", content = @OpenApiContent(from = ServiceOrder.class)),
        @OpenApiResponse(status = "400", description = "Malformed service order id"),
        @OpenApiResponse(status = "404", description = "Service order not found"),
        @OpenApiResponse(status = "409", description = "Service order not in EM_LAVAGEM status")
      })
  private static void registerComplete(Jdbi jdbi, AppConfig appConfig) {
    patch(
        BY_ID_PATH + "/complete",
        JavalinRouteAdapter.adapt(
            ServiceOrderModule.completeServiceOrderController(jdbi, appConfig)));
  }

  @OpenApi(
      path = BY_ID_PATH,
      methods = HttpMethod.PATCH,
      summary = "Register manual payment and washer commission (PRONTO -> FINALIZADO)",
      tags = {"Service Orders"},
      pathParams = @OpenApiParam(name = "id", type = String.class, required = true),
      requestBody =
          @OpenApiRequestBody(content = @OpenApiContent(from = FinalizeServiceOrderRequest.class)),
      responses = {
        @OpenApiResponse(status = "200", content = @OpenApiContent(from = ServiceOrder.class)),
        @OpenApiResponse(status = "400", description = "Malformed service order id"),
        @OpenApiResponse(status = "404", description = "Service order or service price not found"),
        @OpenApiResponse(status = "409", description = "Service order not in PRONTO status")
      })
  private static void registerFinalize(Jdbi jdbi) {
    patch(
        BY_ID_PATH + "/finalize",
        JavalinRouteAdapter.adapt(ServiceOrderModule.finalizeServiceOrderController(jdbi)));
  }

  @OpenApi(
      path = BY_ID_PATH,
      methods = HttpMethod.GET,
      summary = "Track a service order's current status (RF-06)",
      tags = {"Service Orders"},
      pathParams = @OpenApiParam(name = "id", type = String.class, required = true),
      responses = {
        @OpenApiResponse(status = "200", content = @OpenApiContent(from = ServiceOrder.class)),
        @OpenApiResponse(status = "400", description = "Malformed service order id"),
        @OpenApiResponse(status = "404", description = "Service order not found")
      })
  private static void registerGetById(Jdbi jdbi) {
    get(
        BY_ID_PATH,
        JavalinRouteAdapter.adapt(ServiceOrderModule.getServiceOrderByIdController(jdbi)));
  }

  @OpenApi(
      path = CUSTOMER_SERVICE_ORDERS_PATH,
      methods = HttpMethod.GET,
      summary = "List a customer's service orders, most recently updated first (RF-06)",
      tags = {"Service Orders"},
      pathParams = @OpenApiParam(name = "id", type = String.class, required = true),
      responses = {
        @OpenApiResponse(status = "200", content = @OpenApiContent(from = ServiceOrder[].class)),
        @OpenApiResponse(status = "400", description = "Malformed customer id"),
        @OpenApiResponse(status = "404", description = "Customer not found")
      })
  private static void registerListByCustomer(Jdbi jdbi) {
    get(
        CUSTOMER_SERVICE_ORDERS_PATH,
        JavalinRouteAdapter.adapt(CustomerModule.listServiceOrdersByCustomerController(jdbi)));
  }
}
